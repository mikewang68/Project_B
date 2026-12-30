package com.bproject.safety.module.alert.repository;

import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertPageResult;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.support.demo.DemoClearableStore;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/**
 * 进程内告警存储（Backend Demo 专用）：本地无需 openGauss 即可运行全部告警接口。
 *
 * <p>使用 ConcurrentHashMap 保证可见性；写操作在 Service 层对单条告警加对象锁，
 * 保证"状态变更 + 时间线追加"的原子性。</p>
 *
 * <p>Phase B：copy-on-read / copy-on-write——find/save 均经过 {@link DemoAlert#copy()}（深拷贝
 * timeline / linkage / treatment / edgeReplay）；修改 find 返回对象但不 save 不会落库，
 * 与未来 JDBC 实现语义一致。清空仅通过 {@link DemoClearableStore} 供 Demo / Test 使用。</p>
 */
@Repository
@Profile("!server")
public class InMemoryAlertRepository implements AlertRepository, DemoClearableStore {

    private final ConcurrentHashMap<String, DemoAlert> store = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired
    public InMemoryAlertRepository(Clock clock) {
        this.clock = clock;
    }

    /** 兼容无参构造（部分单元测试直接 new；使用系统时钟）。 */
    public InMemoryAlertRepository() {
        this(Clock.systemDefaultZone());
    }

    private static final Comparator<DemoAlert> TIME_DESC = Comparator
            .comparing((DemoAlert a) -> a.occurredAt, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(a -> a.id, Comparator.nullsLast(Comparator.reverseOrder()));

    @Override
    public List<DemoAlert> findAll() {
        return store.values().stream().map(DemoAlert::copy).sorted(TIME_DESC).toList();
    }

    @Override
    public List<DemoAlert> findRecent(int limit) {
        int capped = Math.max(1, limit);
        return store.values().stream()
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .sorted(TIME_DESC)
                .limit(capped)
                .map(DemoAlert::copy)
                .toList();
    }

    @Override
    public List<DemoAlert> findOpenAlerts(int limit) {
        int capped = Math.max(1, limit);
        return store.values().stream()
                .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode)
                        && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .sorted(TIME_DESC)
                .limit(capped)
                .map(DemoAlert::copy)
                .toList();
    }

    @Override
    public Optional<DemoAlert> findLatestOpenByRisk(String riskCode) {
        if (riskCode == null || riskCode.isBlank()) {
            return Optional.empty();
        }
        return store.values().stream()
                .filter(a -> riskCode.equals(a.riskCode)
                        && !AlertStatuses.CLOSED.equals(a.statusCode)
                        && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .sorted(TIME_DESC)
                .findFirst()
                .map(DemoAlert::copy);
    }

    @Override
    public long countOccurredSince(OffsetDateTime since) {
        if (since == null) {
            return store.values().stream()
                    .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                    .count();
        }
        return store.values().stream()
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .filter(a -> a.occurredAt != null && !a.occurredAt.isBefore(since))
                .count();
    }

    @Override
    public List<DemoAlert> filter(AlertQuery q) {
        return store.values().stream()
                .map(DemoAlert::copy)
                .filter(a -> matchKeyword(q.keyword(), a))
                .filter(a -> noMatchIfInvalid(q.risk(), RiskLevels.normalize(q.risk()), a.riskCode))
                .filter(a -> q.status() == null || AlertStatuses.filterCodes(q.status()).contains(a.statusCode))
                .filter(a -> q.area() == null || q.area().equals(a.area))
                .filter(a -> q.eventType() == null || q.eventType().equals(a.eventType))
                .filter(a -> q.deviceCode() == null || q.deviceCode().equals(a.target)
                        || q.deviceCode().equals(com.bproject.safety.module.alert.model.DeviceCodeNormalizer.normalize(a.target)))
                .filter(a -> q.source() == null || q.source().equals(a.source))
                // Phase A：责任人筛选同时支持 userCode（USR-*）、姓名快照（可能含角色前缀）
                .filter(a -> q.assignee() == null
                        || q.assignee().equals(a.assigneeUserCode)
                        || (a.assignee != null && a.assignee.contains(q.assignee())))
                .filter(a -> matchTimeRange(q, a))
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .sorted(TIME_DESC)
                .toList();
    }

    @Override
    public AlertPageResult page(AlertQuery q) {
        List<DemoAlert> all = filter(q);
        int from = Math.min((q.page() - 1) * q.pageSize(), all.size());
        int to = Math.min(from + q.pageSize(), all.size());
        return new AlertPageResult(q.page(), q.pageSize(), all.size(), all.subList(from, to));
    }

    @Override
    public Optional<DemoAlert> findById(String id) {
        DemoAlert a = store.get(id);
        return a == null ? Optional.empty() : Optional.of(a.copy());
    }

    @Override
    public Optional<DemoAlert> findOpenByDedupKey(String dedupKey) {
        if (dedupKey == null || dedupKey.isBlank()) {
            return Optional.empty();
        }
        return store.values().stream()
                .filter(a -> dedupKey.equals(a.dedupKey)
                        && !AlertStatuses.CLOSED.equals(a.statusCode)
                        && !AlertStatuses.CANCELLED.equals(a.statusCode))
                .findFirst()
                .map(DemoAlert::copy);
    }

    @Override
    public DemoAlert save(DemoAlert alert) {
        DemoAlert persisted = alert.copy();
        if (persisted.updatedAt == null) {
            persisted.updatedAt = OffsetDateTime.now(clock);
        }
        store.put(alert.id, persisted);
        return persisted.copy();
    }

    @Override
    public long count() {
        return store.size();
    }

    @Override
    public java.util.Map<String, Long> countByStatus() {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        store.values().stream()
                .filter(a -> !com.bproject.safety.module.alert.model.AlertStatuses.CANCELLED.equals(a.statusCode))
                .forEach(a -> out.merge(a.statusCode, 1L, Long::sum));
        return out;
    }

    @Override
    public java.util.Map<String, Long> countOpenByRisk() {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        store.values().stream()
                .filter(a -> !AlertStatuses.CLOSED.equals(a.statusCode))
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .forEach(a -> out.merge(a.riskCode, 1L, Long::sum));
        return out;
    }

    @Override
    public java.util.Map<String, Long> countByEventType() {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        store.values().stream()
                .filter(a -> !com.bproject.safety.module.alert.model.AlertStatuses.CANCELLED.equals(a.statusCode))
                .forEach(a ->
                        out.merge(a.eventType == null ? a.title : a.eventType, 1L, Long::sum));
        return out;
    }

    /** 与 JDBC summarize 语义一致：同源数据单遍计算（test/dev profile 数据量小，直算即可）。 */
    @Override
    public AlertScopeSummary summarize(AlertQuery query) {
        // CANCELLED = 逻辑删除：统计口径与物理删除等效隐藏（ surge 回滚即置 CANCELLED）
        List<DemoAlert> scope = filter(query).stream()
                .filter(a -> !AlertStatuses.CANCELLED.equals(a.statusCode))
                .toList();
        Map<String, Long> byStatus = new java.util.LinkedHashMap<>();
        Map<String, Long> byRisk = new java.util.LinkedHashMap<>();
        Map<String, Long> byArea = new java.util.LinkedHashMap<>();
        Map<String, Long> byAreaHigh = new java.util.LinkedHashMap<>();
        Map<String, Long> byTarget = new java.util.LinkedHashMap<>();
        Map<String, Long> byEventType = new java.util.LinkedHashMap<>();
        Map<String, Long> byEventTypeHigh = new java.util.LinkedHashMap<>();
        long severeOpen = 0;
        long urgentOpen = 0;
        for (DemoAlert a : scope) {
            byStatus.merge(nz(a.statusCode), 1L, Long::sum);
            byRisk.merge(nz(a.riskCode), 1L, Long::sum);
            boolean high = com.bproject.safety.module.alert.model.RiskLevels.isHigh(a.riskCode);
            byArea.merge(nz(a.area), 1L, Long::sum);
            if (high) {
                byAreaHigh.merge(nz(a.area), 1L, Long::sum);
                byEventTypeHigh.merge(a.eventType == null ? nz(a.title) : a.eventType, 1L, Long::sum);
            }
            byTarget.merge(nz(a.target), 1L, Long::sum);
            byEventType.merge(a.eventType == null ? nz(a.title) : a.eventType, 1L, Long::sum);
            if (com.bproject.safety.module.alert.model.RiskLevels.SEVERE.equals(a.riskCode)
                    && !AlertStatuses.CLOSED.equals(a.statusCode)) {
                severeOpen++;
            }
            if (com.bproject.safety.module.alert.model.RiskLevels.URGENT.equals(a.riskCode)
                    && !AlertStatuses.CLOSED.equals(a.statusCode)) {
                urgentOpen++;
            }
        }
        return new AlertScopeSummary(scope.size(), severeOpen, urgentOpen,
                byStatus, byRisk, byArea, byAreaHigh, byTarget, byEventType, byEventTypeHigh,
                avgSecondsTo(scope, java.util.Set.of(com.bproject.safety.module.alert.model.AlertTimelineEventTypes.CONFIRMED)),
                avgSecondsTo(scope, java.util.Set.of(com.bproject.safety.module.alert.model.AlertTimelineEventTypes.CLOSED)));
    }

    // ---------- 复查②：趋势桶（内存流式分组，口径与 JDBC 一致） ----------

    private static final java.time.ZoneId TREND_ZONE = java.time.ZoneId.of("Asia/Shanghai");

    @Override
    public java.util.List<com.bproject.safety.module.alert.repository.AlertTrendBucket> trendByHour(int hours) {
        java.time.OffsetDateTime since = java.time.OffsetDateTime.now(clock).minusHours(hours);
        java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("HH");
        java.util.Map<String, long[]> buckets = new java.util.LinkedHashMap<>();
        store.values().stream()
                .filter(a -> a.occurredAt != null && a.occurredAt.isAfter(since))
                .filter(a -> !com.bproject.safety.module.alert.model.AlertStatuses.CANCELLED.equals(a.statusCode))
                .forEach(a -> {
                    String label = a.occurredAt.atZoneSameInstant(TREND_ZONE).format(fmt) + ":00";
                    long[] arr = buckets.computeIfAbsent(label, k -> new long[2]);
                    arr[0]++;
                    if (com.bproject.safety.module.alert.model.RiskLevels.isHigh(a.riskCode)) {
                        arr[1]++;
                    }
                });
        return buckets.entrySet().stream()
                .map(e -> new com.bproject.safety.module.alert.repository.AlertTrendBucket(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();
    }

    @Override
    public java.util.List<com.bproject.safety.module.alert.repository.AlertTrendBucket> trendByDay(int days) {
        java.time.OffsetDateTime since = java.time.OffsetDateTime.now(clock).minusDays(days);
        java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("MM/dd");
        java.util.Map<String, long[]> buckets = new java.util.LinkedHashMap<>();
        store.values().stream()
                .filter(a -> a.occurredAt != null && a.occurredAt.isAfter(since))
                .filter(a -> !com.bproject.safety.module.alert.model.AlertStatuses.CANCELLED.equals(a.statusCode))
                .forEach(a -> {
                    String label = a.occurredAt.atZoneSameInstant(TREND_ZONE).format(fmt);
                    long[] arr = buckets.computeIfAbsent(label, k -> new long[2]);
                    arr[0]++;
                    if (com.bproject.safety.module.alert.model.RiskLevels.isHigh(a.riskCode)) {
                        arr[1]++;
                    }
                });
        return buckets.entrySet().stream()
                .map(e -> new com.bproject.safety.module.alert.repository.AlertTrendBucket(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();
    }

    private Long avgSecondsTo(List<DemoAlert> scope, java.util.Set<String> eventTypes) {
        List<Long> values = scope.stream()
                .map(a -> secondsToFirst(a, eventTypes))
                .filter(java.util.Objects::nonNull).toList();
        if (values.isEmpty()) {
            return null;
        }
        return Math.round(values.stream().mapToLong(Long::longValue).average().orElse(0));
    }

    /** 与 AnalyticsService.secondsToFirst 同语义：时间线中首个 ≥occurredAt 的目标事件耗时（秒）。 */
    private static Long secondsToFirst(DemoAlert a, java.util.Set<String> eventTypes) {
        if (a.occurredAt == null || a.timeline == null) {
            return null;
        }
        return a.timeline.stream()
                .filter(t -> t.at() != null && t.eventType() != null && eventTypes.contains(t.eventType()))
                .map(t -> t.at()).filter(t -> !t.isBefore(a.occurredAt))
                .min(java.util.Comparator.naturalOrder())
                .map(t -> java.time.Duration.between(a.occurredAt, t).getSeconds())
                .orElse(null);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 清空存储（DemoClearableStore，仅 Demo 场景维护 / 测试调用）。 */
    @Override
    public void clearDemoData() {
        store.clear();
    }

    /**
     * 按编号删除（<b>非</b>正式契约，仅 {@code DemoAlertMaintenance} 的 Demo 突增回滚使用；
     * 真实告警原则上不物理删除）。
     */
    public boolean deleteDemoAlert(String id) {
        return store.remove(id) != null;
    }

    /** 复查-5.1：非法枚举入参（normalize 为 null）不匹配任何行，与 JDBC 路径行为一致，且不 NPE。 */
    private static boolean noMatchIfInvalid(String raw, String normalized, String actual) {
        if (raw == null) {
            return true;
        }
        return normalized != null && normalized.equals(actual);
    }

    private boolean matchKeyword(String kw, DemoAlert a) {
        if (kw == null) {
            return true;
        }
        return contains(a.id, kw) || contains(a.title, kw) || contains(a.target, kw)
                || contains(a.dedupKey, kw) || contains(a.ruleId, kw) || contains(a.assignee, kw)
                || (a.evidence instanceof AlertEvidence.AiEvidence ai && kw.trim().equalsIgnoreCase(ai.camera()));
    }

    private boolean contains(String v, String kw) {
        return v != null && v.contains(kw);
    }

    /**
     * 轻量时间范围筛选：支持 ISO 起止时间（from/to）以及前端现有的"近2小时/今日"口径。
     */
    private static OffsetDateTime parseBoundaryOrThrow(String iso) {
        try {
            return OffsetDateTime.parse(iso.trim());
        } catch (RuntimeException ex) {
            throw com.bproject.safety.common.error.ApiException.badRequest(
                    "时间参数格式非法（要求 ISO-8601 OffsetDateTime）: " + iso);
        }
    }

    /** 复查-P2-4：timeRange 口径落实现（近2小时/近4小时），此前两侧均未消费、筛选静默失效。 */
    private OffsetDateTime timeRangeStart(AlertQuery q) {
        if (q.timeRange() == null) {
            return null;
        }
        return switch (q.timeRange()) {
            case "近2小时" -> OffsetDateTime.now(clock).minusHours(2);
            case "近4小时" -> OffsetDateTime.now(clock).minusHours(4);
            default -> null;
        };
    }

    private boolean matchTimeRange(AlertQuery q, DemoAlert a) {
        OffsetDateTime rangeStart = timeRangeStart(q);
        if (a.occurredAt == null) {
            return q.from() == null && rangeStart == null && q.to() == null;
        }
        if (q.from() != null && a.occurredAt.isBefore(parseBoundaryOrThrow(q.from()))) {
            return false;
        }
        if (rangeStart != null && a.occurredAt.isBefore(rangeStart)) {
            return false;
        }
        if (q.to() != null && a.occurredAt.isAfter(parseBoundaryOrThrow(q.to()))) {
            return false;
        }
        return true;
    }
}
