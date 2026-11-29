import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../core/update_service.dart';

/// 提示已下载但缺少「安装未知应用」权限时的统一文案。
const String kInstallPermissionHint =
    '已下载完成。请在设置里允许「安装未知应用」，返回 App 后会自动继续安装。';

Future<void> showUpdatePrompt(
  BuildContext context,
  UpdateInfo updateInfo,
) async {
  final localReady = await UpdateService.verifiedLocalPackage(updateInfo) != null;
  if (!context.mounted) return;

  final shouldInstall = await showDialog<bool>(
    context: context,
    builder: (dialogContext) {
      final releaseNotes = updateInfo.releaseNotes?.trim();

      return AlertDialog(
        title: const Text('发现新版本'),
        content: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                updateInfo.displayVersion,
                style: Theme.of(dialogContext).textTheme.titleMedium,
              ),
              const SizedBox(height: 8),
              Text(
                localReady
                    ? '安装包已下载并校验完成，可直接安装。'
                    : (releaseNotes?.isNotEmpty == true
                        ? releaseNotes!
                        : '更新包优先通过 GitHub 代理下载'),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialogContext).pop(false),
            child: const Text('稍后'),
          ),
          FilledButton.icon(
            icon: Icon(localReady ? Icons.system_update_alt : Icons.download),
            label: Text(localReady ? '安装更新' : '下载并安装'),
            onPressed: () => Navigator.of(dialogContext).pop(true),
          ),
        ],
      );
    },
  );

  if (shouldInstall != true || !context.mounted) return;
  await runUpdateDownload(context, updateInfo);
}

/// 下载并安装更新。
///
/// 下载由系统 DownloadManager 承载，切后台/进程被冻结都不中断。前台进度弹窗
/// 提供「后台下载」按钮，返回键同样转入后台并给出提示，避免返回后无声无息。
///
/// 若本地已有该校验通过的包（例如上次下载完但没拿到安装权限），直接进入安装，
/// 不再重复下载。
Future<void> runUpdateDownload(
  BuildContext context,
  UpdateInfo updateInfo,
) async {
  final navigator = Navigator.of(context, rootNavigator: true);
  final scaffoldMessenger = ScaffoldMessenger.of(context);

  final localPackage = await UpdateService.verifiedLocalPackage(updateInfo);
  if (localPackage != null) {
    await _startInstall(scaffoldMessenger, localPackage);
    return;
  }
  if (!context.mounted) return;

  final progress = ValueNotifier<double>(0);
  var dialogOpen = true;

  void dismissDialog() {
    if (!dialogOpen) return;
    dialogOpen = false;
    navigator.pop();
  }

  void moveToBackground() {
    if (!dialogOpen) return;
    dismissDialog();
    scaffoldMessenger.showSnackBar(
      const SnackBar(
        content: Text('已转入后台下载，可在通知栏查看进度'),
        duration: Duration(seconds: 4),
      ),
    );
  }

  showDialog<void>(
    context: context,
    barrierDismissible: false,
    builder: (_) {
      return PopScope(
        canPop: false,
        onPopInvokedWithResult: (didPop, _) {
          if (!didPop) moveToBackground();
        },
        child: AlertDialog(
          title: const Text('正在更新'),
          content: ValueListenableBuilder<double>(
            valueListenable: progress,
            builder: (context, value, _) {
              return Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  LinearProgressIndicator(value: value),
                  const SizedBox(height: 12),
                  Text('${(value * 100).toStringAsFixed(0)}%'),
                  const SizedBox(height: 8),
                  Text(
                    '可切到后台下载，完成后通知栏提醒安装',
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                ],
              );
            },
          ),
          actions: [
            TextButton(
              onPressed: moveToBackground,
              child: const Text('后台下载'),
            ),
          ],
        ),
      );
    },
  );

  try {
    final file = await UpdateService.downloadAndVerify(updateInfo, (value) {
      progress.value = value.clamp(0.0, 1.0);
    });
    dismissDialog();
    await UpdateService.showDownloadCompleteNotification();
    await _startInstall(scaffoldMessenger, file);
  } on PlatformException catch (error) {
    dismissDialog();
    _showInstallError(scaffoldMessenger, error);
  } catch (_) {
    dismissDialog();
    scaffoldMessenger.showSnackBar(
      const SnackBar(content: Text('更新失败')),
    );
  } finally {
    progress.dispose();
  }
}

Future<void> _startInstall(
  ScaffoldMessengerState messenger,
  File file,
) async {
  try {
    await UpdateService.installApk(file);
    messenger.showSnackBar(
      const SnackBar(content: Text('已启动系统安装器')),
    );
  } on PlatformException catch (error) {
    _showInstallError(messenger, error);
  } catch (_) {
    messenger.showSnackBar(
      const SnackBar(content: Text('无法启动安装器')),
    );
  }
}

void _showInstallError(
  ScaffoldMessengerState messenger,
  PlatformException error,
) {
  final String message;
  switch (error.code) {
    case 'permission_required':
      message = kInstallPermissionHint;
      break;
    case 'file_not_found':
      message = '更新包已丢失（可能被清理），请重新下载。';
      break;
    case 'permission_unavailable':
      message = '系统没有「安装未知应用」设置入口，请手动安装。';
      break;
    default:
      message = '无法启动安装器：${error.message ?? error.code}';
  }
  messenger.showSnackBar(
    SnackBar(content: Text(message), duration: const Duration(seconds: 6)),
  );
}