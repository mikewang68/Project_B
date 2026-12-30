package com.bproject.safety.module.analytics.service;

import com.bproject.safety.common.realtime.DomainLivePublisher;
import com.bproject.safety.common.realtime.LiveEventTypes;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.AlertTimelineEventTypes;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.model.AlertPageResult;
import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.repository.AlertScopeSummary;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.AreaRisk;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.personnel.repository.PersonnelRepository;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.Dataset;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.EventItem;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.EventPage;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.HotDevice;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.Kpi;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.LevelCount;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.RecentEvent;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.RepeatPerson;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.RiskTypeCount;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.TeamEfficiency;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.TrendPoint;
import com.bproject.safety.module.analytics.dto.AnalyticsDtos.TypeSplit;
import com.bproject.safety.module.projection.shared.RiskClassifier;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * 统计分析聚合服务（Projection / Query）：不维护独立业务数据，全部从 {@link AlertRepository}
 * 实时聚合；人员 / 设备基础台账尚未后端化的部分（班组映射、设备命名、历史趋势基线）显式标注 Demo。
 *
 * <p>“风险突增演示”向告警存储注入一组 demoScenario 事件并广播，因此首页 / 大屏 / 统计同步变化，
 * 恢复时按固定前缀删除，不污染种子数据。</p>
 */
@Service
public class AnalyticsService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MD_HM = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter MD = DateTimeFormatter.ofPattern("MM/dd");
    /** 风险等级按机器 code 排序，展示标签由 RiskLevels 派生。 */
    private static final List<String> LEVEL_CODES = RiskLevels.ORDERED;
    private static final String SURGE_PREFIX = "ALM-SURGE-";
    /** 本周历史桶 DEMO 基线（仅用于无历史时序库时的曲线展示，当天桶永远使用真实计数）。 */
    private static final int[] WEEK_BASELINE = {15, 18, 14, 20, 17, 22};

    private final AlertRepository alerts;
    private final PersonnelRepository personnelRepository;
    private final CollisionRepository collisionRepository;
    private final DomainLivePublisher publisher;
    private final Clock clock;
    /**
     * Phase B：风险突增演示的注入 / 回滚经 Demo 维护组件（deleteById 不属于正式仓储契约）；
     * 仅 simulateSurge 使用，Controller 层已由 DemoFeatureGuard 门控。
     */

    public AnalyticsService(AlertRepository alerts, PersonnelRepository personnelRepository,
                            CollisionRepository collisionRepository,
                            DomainLivePublisher publisher, Clock clock) {
        this.alerts = alerts;
        this.personnelRepository = personnelRepository;
        this.collisionRepository = collisionRepository;
        this.publisher = publisher;
        this.clock = clock;
    }

    /** 一次请求内复用的人员/设备实时台账快照，用于统一解析事件对象编号。 */
    private AnalyticsLedger ledger() {
        return new AnalyticsLedger(
                personnelRepository == null ? List.of() : personnelRepository.findAll(),
                collisionRepository == null ? List.of() : collisionRepository.findAll());
    }

    // ---------- 聚合数据集 ----------

    /** 榜单/趋势的有界样本上限：作用域 ≤ 上限时与全量精确一致；超出时这些面板基于最近样本。 */
    private static final int PANEL_SAMPLE_LIMIT = 2000;

    public Dataset dataset(String period, String from, String to, String area, String team,
                           String type, String level) {
        AnalyticsLedger ledger = ledger();
        // 班组/统计类型为 Java 派生维度、无法 SQL 聚合：设了这些过滤时回退全量行路径（语义与旧版一致）
        if (isFilterValue(team) || isFilterValue(type)) {
            return datasetFromRows(filter(period, from, to, area, team, type, level, null, null, ledger),
                    period, ledger);
        }
        // 压测打磨：KPI/等级/区域/类型分布走 summarize（SQL 聚合，任何规模毫秒级且全量精确）；
        // 班组/设备/人员/趋势为 Java 派生维度，基于有界最近样本（现实窗口内 = 全量精确）。
        AlertQuery scopeQuery = scopeQuery(period, from, to, area, level);
        AlertScopeSummary summary = alerts.summarize(scopeQuery);
        List<DemoAlert> scope = alerts.filterRecent(scopeQuery, PANEL_SAMPLE_LIMIT);

        List<Kpi> kpi = buildKpi(summary);
        List<TrendPoint> trend = buildTrend(scope, period);
        List<RiskTypeCount> riskTypes = summary.byEventType().entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> new RiskTypeCount(e.getKey(), e.getValue(),
                        summary.byEventTypeHigh().getOrDefault(e.getKey(), 0L)))
                .toList();
        List<AreaRisk> areas = summary.byArea().entrySet().stream()
                .map(e -> {
                    long total = e.getValue();
                    long high = summary.byAreaHigh().getOrDefault(e.getKey(), 0L);
                    // DEMO RISK SCORE：总量 + 2×高风险，仅用于排行排序，非正式风险模型
                    return new AreaRisk(e.getKey(), total, high, total + 2 * high);
                })
                .sorted(Comparator.comparingLong(AreaRisk::score).reversed())
                .toList();
        List<TeamEfficiency> teams = buildTeams(scope, ledger);
        List<HotDevice> devices = buildDevices(scope, ledger);
        List<RepeatPerson> persons = buildPersons(scope, ledger);
        List<LevelCount> levels = LEVEL_CODES.stream()
                .map(code -> new LevelCount(RiskLevels.label(code),
                        summary.byRisk().getOrDefault(code, 0L)))
                .toList();
        return new Dataset(kpi, trend, riskTypes, areas, teams, devices, persons, levels, true);
    }

    /** 全量行路径（班组/类型过滤启用时）：语义与 summarize 路径严格一致，仅数据来源不同。 */
    private Dataset datasetFromRows(List<DemoAlert> scope, String period, AnalyticsLedger ledger) {
        List<Kpi> kpi = buildKpiFromRows(scope);
        List<TrendPoint> trend = buildTrend(scope, period);
        List<RiskTypeCount> riskTypes = countMap(scope).entrySet().stream()
                .sorted(Map.Entry.<String, long[]>comparingByValue((a, b) -> Long.compare(b[0], a[0])))
                .map(e -> new RiskTypeCount(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();
        List<AreaRisk> areas = scope.stream().collect(Collectors.groupingBy(a -> nz(a.area), LinkedHashMap::new,
                        Collectors.toList())).entrySet().stream()
                .map(e -> {
                    long high = e.getValue().stream().filter(RiskClassifier::isHighRisk).count();
                    long total = e.getValue().size();
                    return new AreaRisk(e.getKey(), total, high, total + 2 * high);
                })
                .sorted(Comparator.comparingLong(AreaRisk::score).reversed())
                .toList();
        List<TeamEfficiency> teams = buildTeams(scope, ledger);
        List<HotDevice> devices = buildDevices(scope, ledger);
        List<RepeatPerson> persons = buildPersons(scope, ledger);
        List<LevelCount> levels = LEVEL_CODES.stream()
                .map(code -> new LevelCount(RiskLevels.label(code),
                        scope.stream().filter(a -> code.equals(a.riskCode)).count()))
                .toList();
        return new Dataset(kpi, trend, riskTypes, areas, teams, devices, persons, levels, true);
    }

    /** KPI 从聚合摘要构造（与全量行内存聚合口径一致）。 */
    private List<Kpi> buildKpi(AlertScopeSummary summary) {
        long total = summary.total();
        long severe = summary.byRisk().getOrDefault(RiskLevels.SEVERE, 0L);
        long urgent = summary.byRisk().getOrDefault(RiskLevels.URGENT, 0L);
        long high = summary.highTotal();
        Long avgResp = summary.avgConfirmSeconds();
        Long avgClose = summary.avgCloseSeconds();
        long repeated = summary.repeatedTotal();
        List<Kpi> kpi = new ArrayList<>();
        kpi.add(new Kpi("total", "事件总数", String.valueOf(total), 0, "flat", true,
                "Backend 实时聚合（无环比基线）", "hero", null));
        kpi.add(new Kpi("high", "高风险事件", String.valueOf(high), 0, "flat", true,
                "严重 " + severe + " · 紧急 " + urgent, "default", null));
        kpi.add(new Kpi("response", "平均响应时间", fmtDuration(avgResp), 0, "flat", true,
                "发生到确认的平均耗时", "time", avgResp));
        kpi.add(new Kpi("close", "平均关闭时间", fmtDuration(avgClose), 0, "flat", true,
                "发生到关闭的平均耗时", "time", avgClose));
        kpi.add(new Kpi("repeat", "重复风险事件", String.valueOf(repeated), 0, "flat", true,
                "同一对象重复触发的事件数", "default", null));
        return kpi;
    }

    /** 行构造版 KPI（班组/类型过滤回退路径），口径与 buildKpi(AlertScopeSummary) 一致。 */
    private List<Kpi> buildKpiFromRows(List<DemoAlert> scope) {
        long total = scope.size();
        long severe = scope.stream().filter(a -> RiskLevels.SEVERE.equals(a.riskCode)).count();
        long urgent = scope.stream().filter(a -> RiskLevels.URGENT.equals(a.riskCode)).count();
        Long avgResp = average(scope, AnalyticsService::confirmSeconds);
        Long avgClose = average(scope, AnalyticsService::closeSeconds);
        Map<String, List<DemoAlert>> byTarget = scope.stream()
                .collect(Collectors.groupingBy(a -> nz(a.target), LinkedHashMap::new, Collectors.toList()));
        long repeated = byTarget.values().stream().filter(l -> l.size() >= 2).mapToLong(List::size).sum();
        List<Kpi> kpi = new ArrayList<>();
        kpi.add(new Kpi("total", "事件总数", String.valueOf(total), 0, "flat", true,
                "Backend 实时聚合（无环比基线）", "hero", null));
        kpi.add(new Kpi("high", "高风险事件", String.valueOf(severe + urgent), 0, "flat", true,
                "严重 " + severe + " · 紧急 " + urgent, "default", null));
        kpi.add(new Kpi("response", "平均响应时间", fmtDuration(avgResp), 0, "flat", true,
                "发生到确认的平均耗时", "time", avgResp));
        kpi.add(new Kpi("close", "平均关闭时间", fmtDuration(avgClose), 0, "flat", true,
                "发生到关闭的平均耗时", "time", avgClose));
        kpi.add(new Kpi("repeat", "重复风险事件", String.valueOf(repeated), 0, "flat", true,
                "同一对象重复触发的事件数", "default", null));
        return kpi;
    }

    private List<TrendPoint> buildTrend(List<DemoAlert> scope, String period) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        if ("今日".equals(period)) {
            List<TrendPoint> points = new ArrayList<>();
            for (int h = 0; h < 24; h++) {
                final int hour = h;
                long c = scope.stream().filter(a -> a.occurredAt != null
                        && a.occurredAt.atZoneSameInstant(ZONE).getHour() == hour).count();
                long hi = scope.stream().filter(a -> a.occurredAt != null
                        && a.occurredAt.atZoneSameInstant(ZONE).getHour() == hour
                        && RiskClassifier.isHighRisk(a)).count();
                points.add(new TrendPoint(String.format("%02d:00", h), c, hi, false));
            }
            return points;
        }
        int days = "本月".equals(period) ? 30 : 7;
        List<TrendPoint> points = new ArrayList<>();
        for (int i = days - 1; i >= 0; i--) {
            LocalDate day = now.atZoneSameInstant(ZONE).toLocalDate().minusDays(i);
            long c = scope.stream().filter(a -> sameDay(a, day)).count();
            long hi = scope.stream().filter(a -> sameDay(a, day) && RiskClassifier.isHighRisk(a)).count();
            boolean today = i == 0;
            if (!today && com.bproject.safety.config.ScsCentralScope.current() == null) {
                // 历史桶叠加 DEMO 基线（本周固定数组；本月按确定性序列），当天桶只用真实数据
                long base = "本月".equals(period) ? ((i * 7) % 12 + 8)
                        : WEEK_BASELINE[(days - 1 - i) % WEEK_BASELINE.length];
                long baseHigh = base / 7;
                points.add(new TrendPoint(day.format(MD), c + base, hi + baseHigh, true));
            } else {
                points.add(new TrendPoint(day.format(MD), c, hi, false));
            }
        }
        return points;
    }

    private List<TeamEfficiency> buildTeams(List<DemoAlert> scope, AnalyticsLedger ledger) {
        Map<String, List<DemoAlert>> byTeam = scope.stream()
                .collect(Collectors.groupingBy(a -> teamOf(a, ledger), LinkedHashMap::new, Collectors.toList()));
        List<TeamEfficiency> out = new ArrayList<>();
        byTeam.forEach((team, list) -> {
            Long confirm = average(list, AnalyticsService::confirmSeconds);
            Long arrive = average(list, AnalyticsService::arriveSeconds);
            Long close = average(list, AnalyticsService::closeSeconds);
            long closed = list.stream().filter(a -> AlertStatuses.CLOSED.equals(a.statusCode)).count();
            double rate = list.isEmpty() ? 0 : Math.round(closed * 1000.0 / list.size()) / 10.0;
            out.add(new TeamEfficiency(team, confirm, arrive, close, list.size(), rate));
        });
        out.sort(Comparator.comparingLong(TeamEfficiency::eventCount).reversed());
        return out;
    }

    private List<HotDevice> buildDevices(List<DemoAlert> scope, AnalyticsLedger ledger) {
        Map<String, List<DemoAlert>> byDevice = new LinkedHashMap<>();
        Map<String, AnalyticsLedger.DeviceRef> refs = new LinkedHashMap<>();
        for (DemoAlert a : scope) {
            AnalyticsLedger.DeviceRef ref = ledger.resolveDevice(a);
            if (ref == null) {
                continue;
            }
            byDevice.computeIfAbsent(ref.id(), k -> new ArrayList<>()).add(a);
            refs.putIfAbsent(ref.id(), ref);
        }
        List<HotDevice> out = new ArrayList<>();
        byDevice.forEach((id, list) -> {
            AnalyticsLedger.DeviceRef ref = refs.get(id);
            Map<String, Long> split = list.stream().collect(Collectors.groupingBy(
                    RiskClassifier::analyticsType, LinkedHashMap::new, Collectors.counting()));
            Map.Entry<String, Long> primary = split.entrySet().stream()
                    .max(Map.Entry.comparingByValue()).orElse(null);
            List<DemoAlert> sorted = list.stream()
                    .sorted(Comparator.comparing((DemoAlert a) -> a.occurredAt,
                            Comparator.nullsLast(Comparator.reverseOrder()))).toList();
            List<RecentEvent> recent = sorted.stream().limit(5)
                    .map(a -> new RecentEvent(fmtMdHm(a), RiskClassifier.analyticsType(a), a.getRisk())).toList();
            DemoAlert last = sorted.isEmpty() ? null : sorted.get(0);
            List<TypeSplit> typeSplit = split.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .map(e -> new TypeSplit(e.getKey(), e.getValue())).toList();
            String name = ref != null ? ref.name() : RiskClassifier.deviceNameOf(id);
            out.add(new HotDevice(id, name, list.size(),
                    primary == null ? "其他" : primary.getKey(), primary == null ? 0 : primary.getValue(),
                    "flat", last == null ? "" : fmtMdHm(last) + " " + RiskClassifier.analyticsType(last),
                    typeSplit, recent, ref != null && ref.linked()));
        });
        out.sort(Comparator.comparingLong(HotDevice::count).reversed());
        return out.size() <= 6 ? out : out.subList(0, 6);
    }

    private List<RepeatPerson> buildPersons(List<DemoAlert> scope, AnalyticsLedger ledger) {
        Map<String, List<DemoAlert>> byPerson = new LinkedHashMap<>();
        Map<String, AnalyticsLedger.PersonRef> refs = new LinkedHashMap<>();
        for (DemoAlert a : scope) {
            AnalyticsLedger.PersonRef ref = ledger.resolvePerson(a);
            if (ref == null) {
                continue;
            }
            byPerson.computeIfAbsent(ref.id(), k -> new ArrayList<>()).add(a);
            refs.putIfAbsent(ref.id(), ref);
        }
        List<RepeatPerson> out = new ArrayList<>();
        byPerson.forEach((pid, list) -> {
            AnalyticsLedger.PersonRef ref = refs.get(pid);
            Map<String, Long> byType = list.stream().collect(Collectors.groupingBy(
                    RiskClassifier::analyticsType, Collectors.counting()));
            String mainType = byType.entrySet().stream().max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse("其他");
            String name = ref != null && ref.linked()
                    ? ref.name() : RiskClassifier.personNameOf(list.get(0).target, pid);
            List<String> recent = list.stream()
                    .sorted(Comparator.comparing((DemoAlert a) -> a.occurredAt,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .limit(3).map(a -> fmtMdHm(a) + " " + brief(a)).toList();
            out.add(new RepeatPerson(pid, name,
                    ref != null && ref.linked() && ref.team() != null && !ref.team().isBlank()
                            ? ref.team() : teamOf(list.get(0), ledger),
                    list.size(), mainType, recent, ref != null && ref.linked()));
        });
        out.sort(Comparator.comparingLong(RepeatPerson::count).reversed());
        return out.size() <= 6 ? out : out.subList(0, 6);
    }

    // ---------- 明细分页 ----------

    public EventPage events(String period, String from, String to, String area, String team, String type,
                            String level, String deviceId, String person, int page, int pageSize) {
        int p = Math.max(1, page);
        // 复查修正：直连构造绕过了 AlertQuery.of 的 200 上限，这里显式钳制防 LIMIT 被撑爆
        int size = pageSize <= 0 ? 10 : Math.min(pageSize, 200);
        AnalyticsLedger ledger = ledger();
        // 设了 Java 派生过滤（班组/类型/设备/人员）时回退全量行内存分页（语义与旧版一致）
        boolean hasDerivedFilters = isFilterValue(team) || isFilterValue(type)
                || isFilterValue(deviceId) || isFilterValue(person);
        if (hasDerivedFilters) {
            List<DemoAlert> scope = filter(period, from, to, area, team, type, level, deviceId, person, ledger);
            List<EventItem> items = scope.stream().map(a -> toEventItem(a, ledger)).toList();
            int start = Math.min((p - 1) * size, items.size());
            int end = Math.min(start + size, items.size());
            return new EventPage(p, size, items.size(), items.subList(start, end));
        }
        // 压测打磨：无派生过滤走存储侧 count + LIMIT/OFFSET 分页（6 万行 495ms → 毫秒级）
        AlertQuery base = scopeQuery(period, from, to, area, level);
        AlertQuery pageQuery = new AlertQuery(base.keyword(), base.risk(), null, base.area(),
                null, null, null, null, base.from(), base.to(), p, size);
        AlertPageResult result = alerts.page(pageQuery);
        List<EventItem> items = result.list().stream().map(a -> toEventItem(a, ledger)).toList();
        return new EventPage(result.page(), result.pageSize(), result.total(), items);
    }

    public Map<String, Object> deviceDetail(String id) {
        AnalyticsLedger ledger = ledger();
        String canonical = AnalyticsLedger.normalizeDeviceId(id);
        // 先按编号 / 台账名称在存储侧粗筛，再按统一设备编号精确匹配（兼容旧编号别名）
        List<DemoAlert> scope = alerts.findRecentByObjectTerms(
                        ledger.deviceSearchTerms(id), PANEL_SAMPLE_LIMIT).stream()
                .filter(a -> matchesDevice(a, id, ledger) || matchesDevice(a, canonical, ledger))
                .toList();
        HotDevice device = buildDevices(scope, ledger).stream()
                .filter(d -> d.deviceId().equals(canonical) || d.deviceId().equals(id))
                .findFirst().orElse(null);
        String resolvedId = device != null ? device.deviceId() : canonical;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deviceId", resolvedId);
        out.put("detail", device);
        out.put("events", scope.stream().map(a -> toEventItem(a, ledger)).toList());
        return out;
    }

    public Map<String, Object> personDetail(String id) {
        AnalyticsLedger ledger = ledger();
        // 同 deviceDetail：存储侧粗筛后按统一人员台账编号解析，兼容旧编号 / 工号 / 姓名匹配
        List<DemoAlert> scope = alerts.findRecentByObjectTerms(
                        ledger.personSearchTerms(id), PANEL_SAMPLE_LIMIT).stream()
                .filter(a -> matchesPerson(a, id, ledger)
                        || (a.target != null && a.target.contains(id)))
                .toList();
        RepeatPerson person = buildPersons(scope, ledger).stream()
                .filter(p -> p.personId().equals(id))
                .findFirst().orElse(null);
        if (person == null) {
            person = buildPersons(scope, ledger).stream().findFirst().orElse(null);
        }
        String resolvedId = person != null ? person.personId() : id;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("personId", resolvedId);
        out.put("detail", person);
        out.put("events", scope.stream().map(a -> toEventItem(a, ledger)).toList());
        return out;
    }

    // ---------- 风险突增演示（SIMULATED） ----------

    public synchronized Map<String, Object> simulateSurge(String area, Boolean active) {
        String targetArea = area == null || area.isBlank() ? "装卸区 A" : area;
        boolean turnOn = active == null || active;
        if (turnOn) {
            // 幂等守卫按"存在非 CANCELLED 的突增告警"判定：CANCELLED 行保留在库（防删触发器），
            // 重开时必须重注入（injectSurge 复用同 ID 经 save 更新回 PENDING_CONFIRM），
            // 否则守卫会被残留 CANCELLED 行误判为"已注入"导致二次开启无数据。
            boolean hasLiveSurge = alerts.findAll().stream().anyMatch(a -> a.id != null
                    && a.id.startsWith(SURGE_PREFIX) && !AlertStatuses.CANCELLED.equals(a.statusCode));
            if (!hasLiveSurge) {
                injectSurge(targetArea);
            }
        } else {
            // 回滚为状态转换（CANCELLED）：server profile 防删触发器禁止物理 DELETE，
            // 且 CANCELLED 在所有查询/指标中与物理删除等效隐藏。
            alerts.findAll().stream()
                    .filter(a -> a.id != null && a.id.startsWith(SURGE_PREFIX)
                            && !AlertStatuses.CANCELLED.equals(a.statusCode))
                    .forEach(a -> {
                        a.statusCode = AlertStatuses.CANCELLED;
                        a.updatedAt = OffsetDateTime.now(clock);
                        alerts.save(a);
                    });
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", turnOn);
        out.put("area", targetArea);
        out.put("dataset", dataset("本周", null, null, null, null, null, null));
        return out;
    }

    private void injectSurge(String area) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        String[][] plan = {
                {"01", "赵磊（P-1003）", "紧急", "待确认", "0"},
                {"02", "王强（P-1008）", "严重", "处理中", "3"},
                {"03", "外协人员 P-1091", "严重", "待确认", "7"},
                {"04", "赵磊（P-1003）", "严重", "已关闭", "26"},
                {"05", "李伟（P-1015）", "预警", "处理中", "30"},
                {"06", "王强（P-1008）", "严重", "待确认", "49"},
        };
        int seq = 0;
        int seqNo = 1;
        for (String[] p : plan) {
            DemoAlert a = new DemoAlert();
            a.id = SURGE_PREFIX + p[0];
            a.title = "人员进入" + area + "危险区域";
            // 演示装配：中文入参一次性转机器 code（非运行时判断）。
            a.riskCode = RiskLevels.fromLabel(p[2]);
            a.eventType = "危险区域闯入";
            a.time = now.minusHours(Long.parseLong(p[4])).toLocalTime()
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            a.area = area;
            a.target = p[1];
            a.source = "人员安全";
            a.statusCode = AlertStatuses.fromLabel(p[3]);
            a.assignee = "安全员 王建国";
            a.ruleId = "RULE-PER-001";
            a.ruleVersion = "v3.3";
            a.durationSec = 0;
            a.linkage = List.of();
            a.occurredAt = now.minusHours(Long.parseLong(p[4]));
            a.updatedAt = now;
            a.timeline = List.of(new com.bproject.safety.module.alert.model.TimelineEvent(
                    a.time, a.occurredAt, "风险突增演示：人员进入危险区域", "done",
                    AlertTimelineEventTypes.CREATED, seqNo));
            alerts.save(a);
            seq++;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("alertId", a.id);
            data.put("status", a.getStatus());
            data.put("statusCode", a.statusCode);
            data.put("level", a.getRisk());
            data.put("riskCode", a.riskCode);
            publisher.publish(LiveEventTypes.ALERT_NEW, data);
            seqNo++;
        }
    }

    // ---------- 过滤 / 计算辅助 ----------

    /** 作用域查询（时间窗 + 区域 + 风险等级三个直接列条件下推存储侧）。 */
    private AlertQuery scopeQuery(String period, String from, String to, String area, String level) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        OffsetDateTime start;
        OffsetDateTime end = now.plusMinutes(1);
        if (from != null && !from.isBlank()) {
            start = parseBoundaryOrThrow(from);
        } else {
            start = switch (nz(period)) {
                // 今日 = 场区时区当天 0 点起，与大屏“今日告警”口径一致
                case "今日" -> now.atZoneSameInstant(ZONE).toLocalDate().atStartOfDay(ZONE).toOffsetDateTime();
                case "本月" -> now.minusDays(31);
                default -> now.minusDays(7);
            };
        }
        if (to != null && !to.isBlank()) {
            end = parseBoundaryOrThrow(to);
        }
        // Step 8 / P0-4：列条件下推；occurredAt 为空的行不进入窗口结果（库表 occurred_at 为 NOT NULL）
        String riskCode = level == null || level.isBlank() || AlertQuery.ALL.equals(level)
                ? null : RiskLevels.normalize(level);
        String areaFilter = area == null || area.isBlank() || AlertQuery.ALL.equals(area) ? null : area;
        return new AlertQuery(null, riskCode, null, areaFilter, null, null, null,
                null, start.toString(), end.toString(), 1, 1);
    }

    private static OffsetDateTime parseBoundaryOrThrow(String iso) {
        try {
            return OffsetDateTime.parse(iso.trim());
        } catch (RuntimeException ex) {
            throw com.bproject.safety.common.error.ApiException.badRequest(
                    "时间参数格式非法（要求 ISO-8601 OffsetDateTime）: " + iso);
        }
    }

    private static boolean isFilterValue(String v) {
        return v != null && !v.isBlank() && !AlertQuery.ALL.equals(v);
    }

    private List<DemoAlert> filter(String period, String from, String to, String area, String team,
                                  String type, String level, String deviceId, String person,
                                  AnalyticsLedger ledger) {
        // 班组 / 统计类型 / 设备 / 人员为 Java 派生维度（统一解析到实时台账编号后过滤），
        // 保留在列条件收敛后的结果集上内存过滤。
        AlertQuery scopeQuery = scopeQuery(period, from, to, area, level);
        return alerts.filter(scopeQuery).stream()
                .filter(a -> team == null || team.isBlank() || AlertQuery.ALL.equals(team)
                        || team.equals(teamOf(a, ledger)))
                .filter(a -> type == null || type.isBlank() || AlertQuery.ALL.equals(type)
                        || type.equals(RiskClassifier.analyticsType(a)))
                .filter(a -> deviceId == null || deviceId.isBlank()
                        || matchesDevice(a, deviceId, ledger))
                .filter(a -> person == null || person.isBlank()
                        || matchesPerson(a, person, ledger))
                .sorted(Comparator.comparing((DemoAlert a) -> a.occurredAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    private boolean matchesDevice(DemoAlert alert, String filterId, AnalyticsLedger ledger) {
        String canonical = AnalyticsLedger.normalizeDeviceId(filterId);
        AnalyticsLedger.DeviceRef ref = ledger.resolveDevice(alert);
        if (ref != null && (canonical.equals(ref.id()) || filterId.equals(ref.id()))) {
            return true;
        }
        String legacy = RiskClassifier.deviceIdOf(alert.target);
        return filterId.equals(legacy) || canonical.equals(legacy);
    }

    private boolean matchesPerson(DemoAlert alert, String filterId, AnalyticsLedger ledger) {
        AnalyticsLedger.PersonRef ref = ledger.resolvePerson(alert);
        if (ref != null && filterId.equals(ref.id())) {
            return true;
        }
        return filterId.equals(RiskClassifier.personIdOf(alert.target));
    }

    private Map<String, long[]> countMap(List<DemoAlert> scope) {
        Map<String, long[]> map = new LinkedHashMap<>();
        for (DemoAlert a : scope) {
            String t = RiskClassifier.analyticsType(a);
            long[] arr = map.computeIfAbsent(t, k -> new long[2]);
            arr[0]++;
            if (RiskClassifier.isHighRisk(a)) {
                arr[1]++;
            }
        }
        return map;
    }

    private EventItem toEventItem(DemoAlert a, AnalyticsLedger ledger) {
        Integer duration = a.durationSec > 0 ? a.durationSec : null;
        AnalyticsLedger.DeviceRef device = ledger.resolveDevice(a);
        AnalyticsLedger.PersonRef person = ledger.resolvePerson(a);
        return new EventItem(a.id, a.occurredAt == null ? a.time : a.occurredAt.atZoneSameInstant(ZONE)
                .format(MD_HM), RiskClassifier.analyticsType(a), a.area, a.target, a.getRisk(), a.getStatus(),
                duration, teamOf(a, ledger),
                device == null ? null : device.id(),
                person == null ? null : person.id(),
                device != null && device.linked(),
                person != null && person.linked());
    }

    /** 班组归属优先取已匹配的人员台账班组，避免旧 target 快照把人员工号误当设备归到设备维保班。 */
    private String teamOf(DemoAlert a, AnalyticsLedger ledger) {
        AnalyticsLedger.PersonRef person = ledger.resolvePerson(a);
        if (person != null && person.linked() && person.team() != null && !person.team().isBlank()) {
            return person.team();
        }
        return RiskClassifier.teamOf(a);
    }

    private boolean sameDay(DemoAlert a, LocalDate day) {
        return a.occurredAt != null && a.occurredAt.atZoneSameInstant(ZONE).toLocalDate().equals(day);
    }

    private static Long confirmSeconds(DemoAlert a) {
        return secondsToFirst(a, java.util.Set.of(AlertTimelineEventTypes.CONFIRMED));
    }

    private static Long arriveSeconds(DemoAlert a) {
        // 接单 / 到场均视为现场到达链路节点
        return secondsToFirst(a, java.util.Set.of(
                AlertTimelineEventTypes.ACCEPTED, AlertTimelineEventTypes.ARRIVED));
    }

    private static Long closeSeconds(DemoAlert a) {
        return secondsToFirst(a, java.util.Set.of(AlertTimelineEventTypes.CLOSED));
    }

    /** 时长统计只依赖机器 eventType（F-12），不再用中文 text 关键字匹配。 */
    private static Long secondsToFirst(DemoAlert a, java.util.Set<String> eventTypes) {
        if (a.occurredAt == null || a.timeline == null) {
            return null;
        }
        return a.timeline.stream()
                .filter(t -> t.at() != null && t.eventType() != null && eventTypes.contains(t.eventType()))
                .map(TimelineEvent::at).filter(t -> !t.isBefore(a.occurredAt))
                .min(Comparator.naturalOrder())
                .map(t -> Duration.between(a.occurredAt, t).getSeconds())
                .orElse(null);
    }

    private interface SecFunction {
        Long apply(DemoAlert a);
    }

    private Long average(List<DemoAlert> list, SecFunction fn) {
        List<Long> values = list.stream().map(fn::apply).filter(java.util.Objects::nonNull).toList();
        if (values.isEmpty()) {
            return null;
        }
        return Math.round(values.stream().mapToLong(Long::longValue).average().orElse(0));
    }

    private static String fmtDuration(Long sec) {
        if (sec == null) {
            return "--";
        }
        long m = sec / 60;
        long s = sec % 60;
        if (m < 60) {
            return m + "m " + s + "s";
        }
        return (m / 60) + "h " + (m % 60) + "m";
    }

    private String fmtMdHm(DemoAlert a) {
        return a.occurredAt == null ? nz(a.time) : a.occurredAt.atZoneSameInstant(ZONE).format(MD_HM);
    }

    private String brief(DemoAlert a) {
        String t = RiskClassifier.analyticsType(a);
        return t + " · " + nz(a.area);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
