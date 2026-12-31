package com.bproject.ehm.monitoring.application;

import com.bproject.ehm.alarm.domain.model.Alarm;
import com.bproject.ehm.alarm.ports.AlarmRepository;
import com.bproject.ehm.asset.application.AssetQueryFacade;
import com.bproject.ehm.asset.application.DeviceView;
import com.bproject.ehm.asset.domain.model.MeasurementPoint;
import com.bproject.ehm.asset.ports.MeasurementPointRepository;
import com.bproject.ehm.monitoring.domain.model.PointQualitySnapshot;
import com.bproject.ehm.monitoring.domain.model.QualityStatus;
import com.bproject.ehm.monitoring.ports.PointQualityRepository;
import com.bproject.ehm.shared.page.PageQuery;
import com.bproject.ehm.shared.page.PageResult;
import com.bproject.ehm.simulation.FleetSyntheticData;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class FleetMonitorService {
    // Verified physical run/stop feedback only, not a command or a static dossier field.
    public static final String RUN_FEEDBACK = "ehms_operating_running";
    private final AssetQueryFacade assets;
    private final AlarmRepository alarms;
    private final MeasurementPointRepository points;
    private final PointQualityRepository quality;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private FleetSyntheticData synthetic;

    public FleetMonitorService(AssetQueryFacade assets, AlarmRepository alarms, MeasurementPointRepository points,
                               PointQualityRepository quality) {
        this.assets = assets;
        this.alarms = alarms;
        this.points = points;
        this.quality = quality;
    }

    public PageResult<Card> list(PageQuery query) {
        var page = assets.list(query, null, null, null);
        var codes = page.content().stream().map(DeviceView::code).collect(Collectors.toSet());
        var deviceAlarms = alarms.findForDevices(codes).stream().filter(FleetMonitorService::active)
                .collect(Collectors.groupingBy(Alarm::deviceCode));
        var mapped = points.findEnabledForMetric(codes, RUN_FEEDBACK).stream()
                .filter(FleetMonitorService::physicalMapping).toList();
        var byAsset = mapped.stream().collect(Collectors.groupingBy(MeasurementPoint::assetCode));
        var observations = quality.findByPointCodes(mapped.stream().map(MeasurementPoint::code).toList())
                .stream().collect(Collectors.toMap(PointQualitySnapshot::pointCode, Function.identity()));
        Instant now = Instant.now();
        var frames=synthetic==null?Map.<String,FleetSyntheticData.Frame>of():synthetic.current(codes,now);
        return page.map(d -> {
            var base=card(d,deviceAlarms.getOrDefault(d.code(),List.of()),byAsset.getOrDefault(d.code(),List.of()),observations,now);
            if(synthetic==null||base.alarms()>0||!"UNKNOWN".equals(base.feedbackState())||!FleetSyntheticData.LABEL.equals(d.ready()))return base;
            return Optional.ofNullable(frames.get(d.code())).map(frame->new Card(base.code(),base.name(),base.type(),base.area(),
                    base.animationKey(),frame.state(),"STOPPED".equals(frame.state())?"STOPPED":"NORMAL",
                    frame.reason(),frame.causePoint(),frame.observedAt(),frame.validUntil(),0,0,
                    base.simulatedAlarms(),base.checkedAt())).orElse(base);
        });
    }

    public PageResult<AlarmRow> detail(String code, PageQuery query) {
        String asset = assets.get(code).code();
        var rows = alarms.findForDevices(Set.of(asset)).stream()
                .sorted(Comparator.comparing((Alarm a) -> !active(a))
                        .thenComparing(Alarm::occurredAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Alarm::alarmNo)).toList();
        int from = (int) Math.min((long)query.page() * query.size(), rows.size());
        return PageResult.of(rows.subList(from, Math.min(from + query.size(), rows.size())).stream()
                .map(a -> new AlarmRow(a.alarmNo(), a.component(), a.level(), a.levelClass(), a.summary(),
                        a.status().label(), active(a), simulated(a), a.occurredAt())).toList(), query, rows.size());
    }

    static Card card(DeviceView d, List<Alarm> active, List<MeasurementPoint> mapped,
                     Map<String, PointQualitySnapshot> observed, Instant now) {
        var actual = active.stream().filter(a -> !simulated(a)).toList();
        long severe = actual.stream().filter(FleetMonitorService::severe).count();
        var feedback = feedback(d.code(), mapped, observed, now);
        String state = severe > 0 ? "FAULT" : !actual.isEmpty() ? "WARNING" : feedback.state();
        return new Card(d.code(), d.name(), d.type(), d.area(), d.animationKey(), state, feedback.state(),
                feedback.reason(), feedback.point(), feedback.sourceTime(), feedback.validUntil(),
                actual.size(), severe, active.size() - actual.size(), now);
    }

    private static Feedback feedback(String asset, List<MeasurementPoint> mapped,
                                     Map<String, PointQualitySnapshot> observed, Instant now) {
        if (mapped.isEmpty()) return Feedback.unknown("未配置实测运行反馈");
        if (mapped.size() != 1) return Feedback.unknown("运行反馈配置不唯一，需核实");
        var p = mapped.get(0);
        var q = observed.get(p.code());
        if (q == null || !asset.equals(q.assetCode()) || q.sourceTimestamp() == null)
            return new Feedback("UNKNOWN", "未收到有效实测", p.code(), null, null);
        Instant until = q.sourceTimestamp().plusSeconds(Math.max(30, p.sampleIntervalSeconds() * 5L));
        if (!until.isAfter(now))
            return new Feedback("UNKNOWN", "运行反馈已过期", p.code(), q.sourceTimestamp(), until);
        if (q.sourceTimestamp().isAfter(now) || q.receivedAt() == null || q.receivedAt().isAfter(now)
                || q.status() != QualityStatus.GOOD || q.value() == null
                || q.recheck(true, p.sampleIntervalSeconds(), p.lowerLimit(), p.upperLimit(), now).status() != QualityStatus.GOOD
                || (q.value() != 0d && q.value() != 1d))
            return new Feedback("UNKNOWN", "运行反馈质量异常", p.code(), q.sourceTimestamp(), until);
        boolean running = q.value() == 1d;
        return new Feedback(running ? "NORMAL" : "STOPPED", running ? "有有效运行反馈" : "有有效停运反馈",
                p.code(), q.sourceTimestamp(), until);
    }

    private static boolean physicalMapping(MeasurementPoint point) {
        String protocol = Objects.toString(point.sourceProtocol(), "").trim().toUpperCase(Locale.ROOT);
        String address = Objects.toString(point.sourceAddress(), "").trim();
        return Set.of("OPC-UA","OPC UA","OPC_UA","OPCUA","MODBUS","MODBUS TCP","MODBUS_TCP","PLC","S7","PROFINET").contains(protocol)
                && !address.isBlank() && !Set.of("待确认","待映射","UNMAPPED","—").contains(address.toUpperCase(Locale.ROOT));
    }

    static boolean active(Alarm alarm) {
        return alarm.status() != null && switch (alarm.status()) {
            case CLOSED, SUPPRESSED, INVALID -> false;
            default -> true;
        };
    }

    static boolean severe(Alarm a) {
        if (AlarmRepository.categoryOf(a).equals("DATA_QUALITY")) return false;
        String tone = Objects.toString(a.levelClass(), "").toLowerCase(Locale.ROOT);
        return tone.equals("critical") || tone.equals("severe")
                || "严重".equals(a.level()) || "紧急".equals(a.level());
    }

    static boolean simulated(Alarm a) {
        String source = Objects.toString(a.triggerMethod(), "").toUpperCase(Locale.ROOT);
        return !"RULE_EVENT".equals(AlarmRepository.categoryOf(a))
                || Objects.toString(a.alarmNo(), "").startsWith("SIM-")
                || source.contains("SYNTHETIC") || source.contains("SIMULAT") || source.startsWith("PUBLIC_SIM");
    }

    private record Feedback(String state, String reason, String point, Instant sourceTime, Instant validUntil) {
        static Feedback unknown(String reason) { return new Feedback("UNKNOWN", reason, null, null, null); }
    }
    public record Card(String code, String name, String type, String area, String animationKey, String state,
                       String feedbackState, String feedbackReason, String pointCode, Instant sourceTime,
                       Instant validUntil, int alarms, long severeAlarms, int simulatedAlarms, Instant checkedAt) {}
    public record AlarmRow(String alarmNo, String component, String level, String levelClass, String summary,
                           String status, boolean active, boolean simulated, Instant occurredAt) {}
}
