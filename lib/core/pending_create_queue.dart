import 'dart:convert';

import 'package:shared_preferences/shared_preferences.dart';

/// 离线创建队列：网络中断（errno=103 等）导致创建页面失败时，
/// 把创建请求落盘，下次 App 启动时由首页自动补交。
///
/// 去重策略：补交前按「同数据源 + 同标题 + attemptedAt（放宽 5s）之后创建」查询，
/// 若已存在（说明请求实际已到达但响应丢失），视为成功、不再重复创建。
class PendingCreateEntry {
  const PendingCreateEntry({
    required this.sourceId,
    required this.titleProperty,
    required this.title,
    required this.attemptedAt,
  });

  final String sourceId;
  final String titleProperty;
  final String title;

  /// 首次创建请求**发出**的时刻（不是入队时刻）。
  ///
  /// 去重逻辑依赖它：若原请求实际已到达（响应丢失），页面 created_time
  /// 会早于入队时刻但晚于/接近 attemptedAt，用 attemptedAt 做下界才能查到。
  final DateTime attemptedAt;

  Map<String, dynamic> toJson() => {
        'sourceId': sourceId,
        'titleProperty': titleProperty,
        'title': title,
        'attemptedAt': attemptedAt.toIso8601String(),
      };

  static PendingCreateEntry? fromJson(Map<String, dynamic> json) {
    final sourceId = json['sourceId']?.toString() ?? '';
    final titleProperty = json['titleProperty']?.toString() ?? '';
    final title = json['title']?.toString() ?? '';
    if (sourceId.isEmpty || titleProperty.isEmpty) return null;
    return PendingCreateEntry(
      sourceId: sourceId,
      titleProperty: titleProperty,
      title: title,
      attemptedAt:
          DateTime.tryParse(json['attemptedAt'] as String? ?? '') ??
              DateTime.tryParse(json['enqueuedAt'] as String? ?? '') ??
              DateTime.now(),
    );
  }
}

class PendingCreateQueue {
  static const String _key = 'pending_create_queue';
  static const int _maxEntries = 20;

  static Future<List<PendingCreateEntry>> load() async {
    final prefs = await SharedPreferences.getInstance();
    final raw = prefs.getString(_key);
    if (raw == null || raw.isEmpty) return [];
    try {
      final list = jsonDecode(raw) as List;
      return list
          .whereType<Map>()
          .map((e) => PendingCreateEntry.fromJson(Map<String, dynamic>.from(e)))
          .whereType<PendingCreateEntry>()
          .toList();
    } catch (_) {
      return [];
    }
  }

  static Future<void> add(PendingCreateEntry entry) async {
    final prefs = await SharedPreferences.getInstance();
    final entries = await load();
    // 同数据源同标题的旧条目移除，避免重复补交。
    entries.removeWhere(
      (e) => e.sourceId == entry.sourceId && e.title == entry.title,
    );
    entries.add(entry);
    while (entries.length > _maxEntries) {
      entries.removeAt(0);
    }
    await prefs.setString(
      _key,
      jsonEncode(entries.map((e) => e.toJson()).toList()),
    );
  }

  static Future<void> remove(PendingCreateEntry entry) async {
    final prefs = await SharedPreferences.getInstance();
    final entries = await load();
    entries.removeWhere(
      (e) =>
          e.sourceId == entry.sourceId &&
          e.title == entry.title &&
          e.attemptedAt.isAtSameMomentAs(entry.attemptedAt),
    );
    await prefs.setString(
      _key,
      jsonEncode(entries.map((e) => e.toJson()).toList()),
    );
  }

  static Future<int> count() async => (await load()).length;
}
