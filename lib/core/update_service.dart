import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:http/io_client.dart';
import 'package:package_info_plus/package_info_plus.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'app_logger.dart';
import 'cache_cleanup_service.dart';

class UpdateInfo {
  const UpdateInfo({
    required this.tagName,
    required this.versionCode,
    required this.downloadUrl,
    required this.fallbackDownloadUrl,
    required this.checksumUrl,
    required this.fallbackChecksumUrl,
    required this.releaseUrl,
    this.releaseNotes,
  });

  final String tagName;
  final int versionCode;
  final String downloadUrl;
  final String fallbackDownloadUrl;
  final String checksumUrl;
  final String fallbackChecksumUrl;
  final String releaseUrl;
  final String? releaseNotes;

  String get displayVersion {
    final match = RegExp(
      r'^v(.+)-(\d{8})(\d{2})(\d{2})(\d{2})$',
    ).firstMatch(tagName);
    if (match == null) return tagName;

    String two(String value) => value.padLeft(2, '0');
    return '${match.group(1)} (${match.group(2)} '
        '${two(match.group(3)!)}${two(match.group(4)!)}'
        '${two(match.group(5)!)}';
  }
}

class UpdateService {
  static const String autoUpdatePreferenceKey = 'auto_check_update';
  static const String directUpdatePreferenceKey = 'direct_update';
  static const String notificationPreferenceKey = 'update_notification';
  static const String _owner = 'tomcat927';
  static const String _repository = 'notion-app-android';
  static const String _proxyPrefix = 'https://gh-proxy.com/';
  static const String _manifestUrl =
      'https://gh-proxy.com/https://github.com/tomcat927/notion-app-android/releases/latest/download/latest.json';
  static const String _apiUrl =
      'https://api.github.com/repos/$_owner/$_repository/releases/latest';
  static const MethodChannel _installChannel = MethodChannel(
    'com.notion.app/updater',
  );
  // DownloadManager.STATUS_SUCCESSFUL / STATUS_FAILED
  static const int _dmStatusSuccessful = 8;
  static const int _dmStatusFailed = 16;
  // 已下载并校验通过的包记录：与网络无关，重试/授权返回后可直接复用。
  static const String _readyTagKey = 'update_ready_tag';
  static const String _readyShaKey = 'update_ready_sha';

  /// 直连开启时绕过系统代理（gh-proxy 可国内直连），关闭则走系统代理。
  static Future<http.Client> _updateClient({bool forceProxy = false}) async {
    final prefs = await SharedPreferences.getInstance();
    final direct = prefs.getBool(directUpdatePreferenceKey) ?? true;
    if (!direct || forceProxy) return http.Client();

    final httpClient = HttpClient();
    httpClient.findProxy = (uri) => 'DIRECT';
    return IOClient(httpClient);
  }

  static Future<UpdateInfo?> checkForUpdate() async {
    final packageInfo = await PackageInfo.fromPlatform();
    final currentVersionCode = int.tryParse(packageInfo.buildNumber) ?? 0;
    UpdateInfo? info;
    try {
      info = await _checkFromManifest() ?? await _checkFromGitHubApi();
    } catch (error) {
      await AppLogger.log('Update', 'primary check failed: $error');
    }
    if (info == null) {
      await AppLogger.log('Update', 'trying fallback with system proxy');
      try {
        info = await _checkFromManifest(forceProxy: true) ??
            await _checkFromGitHubApi(forceProxy: true);
      } catch (error) {
        await AppLogger.log('Update', 'fallback check also failed: $error');
      }
    }
    if (info == null) return null;
    await AppLogger.log(
      'Update',
      'current=$currentVersionCode latest=${info.versionCode}',
    );
    return info.versionCode > currentVersionCode ? info : null;
  }

  static Future<UpdateInfo?> _checkFromManifest({bool forceProxy = false}) async {
    try {
      final client = await _updateClient(forceProxy: forceProxy);
      final response = await client
          .get(Uri.parse(_manifestUrl))
          .timeout(const Duration(seconds: 20));
      client.close();
      if (response.statusCode != 200) return null;

      final data = jsonDecode(utf8.decode(response.bodyBytes)) as Map;
      final versionCode = int.tryParse(data['version_code']?.toString() ?? '');
      final apkUrl = data['apk']?.toString() ?? '';
      final fallbackApkUrl = data['github_apk']?.toString() ?? '';
      final checksumUrl = data['apk_sha256']?.toString() ?? '';
      final fallbackChecksumUrl = data['github_apk_sha256']?.toString() ?? '';
      if (versionCode == null ||
          apkUrl.isEmpty ||
          fallbackApkUrl.isEmpty ||
          checksumUrl.isEmpty ||
          fallbackChecksumUrl.isEmpty) {
        return null;
      }

      return UpdateInfo(
        tagName: data['tag_name']?.toString() ?? '',
        versionCode: versionCode,
        downloadUrl: apkUrl,
        fallbackDownloadUrl: fallbackApkUrl,
        checksumUrl: checksumUrl,
        fallbackChecksumUrl: fallbackChecksumUrl,
        releaseUrl: data['release_url']?.toString() ?? '',
        releaseNotes: data['release_notes']?.toString(),
      );
    } catch (error) {
      await AppLogger.log('Update', 'manifest check failed: $error');
      return null;
    }
  }

  static Future<UpdateInfo?> _checkFromGitHubApi({bool forceProxy = false}) async {
    final client = await _updateClient(forceProxy: forceProxy);
    final response = await client
        .get(
          Uri.parse(_apiUrl),
          headers: {
            'Accept': 'application/vnd.github+json',
            'User-Agent': 'notion-app-android',
          },
        )
        .timeout(const Duration(seconds: 20));
    client.close();
    if (response.statusCode != 200) {
      throw Exception('GitHub API HTTP ${response.statusCode}');
    }

    final data = jsonDecode(utf8.decode(response.bodyBytes)) as Map;
    final tagName = data['tag_name']?.toString() ?? '';
    final assets = List<Map<String, dynamic>>.from(data['assets'] ?? []);
    final apk = assets.firstWhere(
      (asset) => (asset['name']?.toString() ?? '').endsWith('.apk'),
    );
    final checksum = assets.firstWhere(
      (asset) => (asset['name']?.toString() ?? '').endsWith('.apk.sha256'),
    );
    final directUrl = apk['browser_download_url']?.toString() ?? '';
    final directChecksumUrl =
        checksum['browser_download_url']?.toString() ?? '';
    final versionCode = _versionCodeFromTag(tagName);
    if (versionCode == null || directUrl.isEmpty || directChecksumUrl.isEmpty) {
      return null;
    }

    return UpdateInfo(
      tagName: tagName,
      versionCode: versionCode,
      downloadUrl: '$_proxyPrefix$directUrl',
      fallbackDownloadUrl: directUrl,
      checksumUrl: '$_proxyPrefix$directChecksumUrl',
      fallbackChecksumUrl: directChecksumUrl,
      releaseUrl: data['html_url']?.toString() ?? '',
      releaseNotes: data['body']?.toString(),
    );
  }

  static Future<File> downloadAndVerify(
    UpdateInfo info,
    void Function(double progress) onProgress,
  ) async {
    // 本地已有该版本且校验通过的包：直接复用，不再走任何网络。
    // （授权返回、进程重启、校验值接口临时不可达时都不应重下 25MB）
    final ready = await verifiedLocalPackage(info);
    if (ready != null) {
      await AppLogger.log('Update', 'reuse verified local package: ${info.tagName}');
      onProgress(1.0);
      return ready;
    }
    await CacheCleanupService.cleanupStartupCaches();
    // 通知栏下载进度依赖系统 DownloadManager 通知，Android 13+ 需运行时授权。
    await ensureNotificationPermission();
    final file = await _updateFile();

    // Check if APK already downloaded and valid — skip re-download
    if (await file.exists() && await file.length() > 0) {
      try {
        final expectedChecksum = await _readChecksumCached(info);
        if (expectedChecksum != null) {
          final actualChecksum = (await _sha256(file)).toLowerCase();
          if (actualChecksum == expectedChecksum.toLowerCase()) {
            await AppLogger.log('Update', 'APK already downloaded, skipping download');
            await _markReady(info, actualChecksum);
            onProgress(1.0);
            return file;
          } else {
            // Checksum mismatch — wrong version or corrupted, delete and re-download
            await file.delete();
          }
        }
      } catch (_) {
        // Checksum check failed — proceed with download
      }
    }

    try {
      final prefs = await SharedPreferences.getInstance();
      final direct = prefs.getBool(directUpdatePreferenceKey) ?? true;
      if (direct) {
        // 系统下载器：进程冻结/被杀不中断，后台完成后由原生侧校验落盘并通知。
        try {
          await _downloadViaSystemManager(info, onProgress);
          return await _verifyDownloadedFile(file, info);
        } catch (error) {
          await AppLogger.log(
            'Update',
            'system download failed, fallback to in-app: $error',
          );
        }
      }
      await _download(
        [info.downloadUrl, info.fallbackDownloadUrl],
        file,
        onProgress,
      );
      return await _verifyDownloadedFile(file, info);
    } catch (error) {
      await AppLogger.log('Update', 'download/verify failed: $error');
      rethrow;
    }
  }

  /// 通过系统 DownloadManager 下载（外部文件中转），完成后由原生侧
  /// 校验 SHA-256 并拷贝到内部规范路径；前台轮询进度与完成状态。
  static Future<void> _downloadViaSystemManager(
    UpdateInfo info,
    void Function(double progress) onProgress,
  ) async {
    final expected = await _readChecksumCached(info);
    if (expected == null) {
      throw Exception('无法获取 SHA-256 校验值');
    }
    final id = await _installChannel.invokeMethod<int>('enqueueUpdateDownload', {
      'url': info.downloadUrl,
      'sha256': expected,
      'title': 'Notion Lite ${info.displayVersion}',
    });
    if (id == null || id <= 0) {
      throw Exception('系统下载器启动失败');
    }
    while (true) {
      await Future<void>.delayed(const Duration(milliseconds: 600));
      final result = await _installChannel
          .invokeMethod<Map<dynamic, dynamic>>('queryUpdateDownload', {'id': id});
      if (result == null) throw Exception('系统下载器查询失败');
      if (result['ready'] == true) {
        onProgress(1.0);
        return;
      }
      final status = (result['status'] as num?)?.toInt() ?? 0;
      final bytes = (result['bytes'] as num?)?.toInt() ?? 0;
      final total = (result['total'] as num?)?.toInt() ?? 0;
      if (total > 0) onProgress((bytes / total).clamp(0.0, 1.0));
      if (status == _dmStatusFailed) {
        throw Exception('系统下载器下载失败');
      }
      if (status == _dmStatusSuccessful) {
        // 完成广播可能被冻结进程拦截：主动触发原生校验落盘。
        await _installChannel.invokeMethod<dynamic>(
          'processUpdateDownload',
          {'id': id},
        );
      }
    }
  }

  /// 校验已落盘的更新包；失败时删除文件并抛出。
  static Future<File> _verifyDownloadedFile(File file, UpdateInfo info) async {
    final expectedChecksum = await _readChecksumCached(info);
    if (expectedChecksum == null) {
      throw Exception('无法获取 SHA-256 校验值');
    }

    final actualChecksum = (await _sha256(file)).toLowerCase();
    if (actualChecksum != expectedChecksum.toLowerCase()) {
      if (await file.exists()) await file.delete();
      throw Exception('SHA-256 校验失败');
    }
    await _markReady(info, actualChecksum);
    return file;
  }

  /// 更新包落盘位置：以原生 `UpdateDownloadManager.canonicalApk()` 为准
  /// （filesDir/apk_updates，不是 cacheDir）。放在 cache 里会被系统/MIUI
  /// 清理器在"去设置授权"的间隙清掉，回来只能重下。旧版本留在 cache 的包
  /// 由原生侧首次访问时自动迁移。
  static Future<File> _updateFile() async {
    String? nativePath;
    try {
      nativePath = await _installChannel.invokeMethod<String>('updatePackagePath');
    } catch (_) {
      // 原生不可用时退回 support 目录，路径语义与 filesDir 一致。
    }

    final file = (nativePath != null && nativePath.isNotEmpty)
        ? File(nativePath)
        : File(path.join(
            (await getApplicationSupportDirectory()).path,
            'apk_updates',
            'notion-app-update.apk',
          ));
    await file.parent.create(recursive: true);
    if (await file.exists()) return file;

    try {
      final tempDir = await getTemporaryDirectory();
      final legacy = File(path.join(tempDir.path, 'apk_updates', 'notion-app-update.apk'));
      if (await legacy.exists() && await legacy.length() > 0) {
        try {
          await legacy.rename(file.path);
        } catch (_) {
          await legacy.copy(file.path);
          await legacy.delete();
        }
      }
    } catch (_) {
      // 迁移是尽力而为，失败则当作没有本地包。
    }
    return file;
  }

  /// 返回本地已下载且校验通过的更新包；没有/版本不符/损坏则返回 null。
  ///
  /// 完全不依赖网络：校验值来自上一次成功下载时落盘的记录。
  static Future<File?> verifiedLocalPackage(UpdateInfo info) async {
    try {
      final prefs = await SharedPreferences.getInstance();
      if (prefs.getString(_readyTagKey) != info.tagName) return null;
      final expected = prefs.getString(_readyShaKey);
      if (expected == null || expected.isEmpty) return null;

      final file = await _updateFile();
      if (!await file.exists() || await file.length() == 0) return null;

      final actual = (await _sha256(file)).toLowerCase();
      if (actual != expected.toLowerCase()) {
        await AppLogger.log('Update', 'local package corrupted, clearing: ${info.tagName}');
        await _clearReadyState(prefs);
        return null;
      }
      return file;
    } catch (error) {
      await AppLogger.log('Update', 'verifiedLocalPackage failed: $error');
      return null;
    }
  }

  static Future<void> _markReady(UpdateInfo info, String sha256) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_readyTagKey, info.tagName);
    await prefs.setString(_readyShaKey, sha256.toLowerCase());
  }

  static Future<void> _clearReadyState(SharedPreferences prefs) async {
    await prefs.remove(_readyTagKey);
    await prefs.remove(_readyShaKey);
  }

  /// 申请 Android 13+ 通知权限；返回当前是否已授权。
  static Future<bool> ensureNotificationPermission() async {
    try {
      return await _installChannel
              .invokeMethod<bool>('ensureNotificationPermission') ??
          false;
    } catch (_) {
      return false;
    }
  }

  /// 推送"更新就绪"通知（受"下载完成通知"开关控制）。
  static Future<void> showDownloadCompleteNotification() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!(prefs.getBool(notificationPreferenceKey) ?? true)) return;
      await _installChannel.invokeMethod<bool>('showUpdateNotification');
    } catch (_) {}
  }

  static Future<void> installApk(File file) async {
    await _installChannel.invokeMethod<bool>('installUpdate', {
      'path': file.path,
    });
  }

  static Future<void> _download(
    List<String> urls,
    File file,
    void Function(double progress) onProgress,
  ) async {
    Object? lastError;
    for (final url in urls) {
      try {
        final client = await _updateClient();
        // 主备链接间切换不再删除半成品（丢断点）；跨版本错拼由最终 SHA-256 校验兜底。
        final request = http.Request('GET', Uri.parse(url));
        final existingBytes = await file.exists() ? await file.length() : 0;
        if (existingBytes > 0) {
          request.headers['Range'] = 'bytes=$existingBytes-';
        }
        final response = await client
            .send(request)
            .timeout(const Duration(seconds: 120));
        if (response.statusCode == 416) {
          await file.delete();
          throw Exception('文件已存在但可能损坏');
        }
        if (response.statusCode != 200 && response.statusCode != 206) {
          throw Exception('HTTP ${response.statusCode}');
        }
        final isResume = response.statusCode == 206;
        final contentLength = response.contentLength ?? 0;
        final totalBytes = isResume ? existingBytes + contentLength : contentLength;
        var receivedBytes = existingBytes;
        final sink = file.openWrite(mode: isResume ? FileMode.append : FileMode.write);
        try {
          await for (final chunk in response.stream) {
            receivedBytes += chunk.length;
            sink.add(chunk);
            onProgress(totalBytes > 0 ? receivedBytes / totalBytes : 0);
          }
          await sink.flush();
          await sink.close();
        } catch (_) {
          await sink.close();
          rethrow;
        } finally {
          client.close();
        }
        if (totalBytes > 0 && await file.length() != totalBytes) {
          throw Exception('下载不完整: ${await file.length()}/$totalBytes');
        }
        return;
      } catch (error) {
        lastError = error;
        await AppLogger.log('Update', 'download failed: $error');
      }
    }
    throw Exception(lastError);
  }

  // 校验值很小且同一 release 固定，下载前后、重试时避免重复拉取。
  static String? _cachedChecksum;
  static String? _cachedChecksumTag;

  static Future<String?> _readChecksumCached(UpdateInfo info) async {
    if (_cachedChecksum != null && _cachedChecksumTag == info.tagName) {
      return _cachedChecksum;
    }
    final value = await _readChecksum([
      info.checksumUrl,
      info.fallbackChecksumUrl,
    ]);
    if (value != null) {
      _cachedChecksum = value;
      _cachedChecksumTag = info.tagName;
    }
    return value;
  }

  static Future<String?> _readChecksum(List<String> urls) async {
    for (final url in urls) {
      try {
        final client = await _updateClient();
        final response = await client
            .get(Uri.parse(url))
            .timeout(const Duration(seconds: 20));
        client.close();
        if (response.statusCode != 200) continue;

        final value = utf8
            .decode(response.bodyBytes)
            .trim()
            .split(RegExp(r'\s+'))
            .first;
        if (value.length == 64) return value;
      } catch (_) {
        // Try the next mirror; a final missing checksum is handled by caller.
      }
    }
    return null;
  }

  static Future<String> _sha256(File file) async {
    return sha256.convert(await file.readAsBytes()).toString();
  }

  static int? _versionCodeFromTag(String tagName) {
    final buildTimeMatch = RegExp(
      r'-(\d{8})(\d{2})(\d{2})(\d{2})$',
    ).firstMatch(tagName);
    if (buildTimeMatch != null) {
      final timestamp = buildTimeMatch.group(1)!;
      final year = int.parse(timestamp.substring(0, 4));
      final month = int.parse(timestamp.substring(4, 6));
      final day = int.parse(timestamp.substring(6, 8));
      final hour = int.parse(buildTimeMatch.group(2)!);
      final minute = int.parse(buildTimeMatch.group(3)!);
      final second = int.parse(buildTimeMatch.group(4)!);

      return DateTime.utc(year, month, day, hour, minute, second)
              .subtract(const Duration(hours: 8))
              .millisecondsSinceEpoch ~/
          1000;
    }

    return int.tryParse(
      RegExp(r'-(\d+)$').firstMatch(tagName)?.group(1) ?? '',
    );
  }
}
