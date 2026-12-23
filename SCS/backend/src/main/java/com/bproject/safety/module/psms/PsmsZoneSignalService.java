package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.FenceOperation;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalInput;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ZoneSignalResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 工艺侧工位围栏启停业务信号服务（API_SCS_EX_ZONE_STATE）。
 *
 * <p>严格隔离边界：
 * <ul>
 *   <li>本服务<strong>仅</strong>接收工艺侧（PSMS/S1）授权来源的工位围栏启停业务意图信号，
 *       与场站网关物理传感入口（{@code POST /api/v1/ingest/zone-state}）完全分离。</li>
 *   <li>严禁改写 {@link com.bproject.safety.module.zone.service.ZoneStateService} 物理传感事实，
 *       亦不直接联动真实控制回路（{@code physicalControlLinked=false}）。</li>
 *   <li>不从工艺在制单步骤号推断围栏启停，必须由本接口显式送达并按 {@code taskVersion} 单调保序。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsZoneSignalService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Set<String> ALLOWED_SOURCES = Set.of("PSMS", "S1", "SVC-PSMS", "PSMS_PROCESS");

    public record ActiveZoneSignal(
            String eventId,
            String source,
            String taskId,
            int taskVersion,
            String canonicalAreaCode,
            String workPosition,
            FenceOperation operation,
            Instant effectiveAt,
            String effectiveAtIso,
            String receivedAtIso) {
    }

    private record StoredEvent(ZoneSignalInput input, ZoneSignalResponse response) {
    }

    private final PsmsScopeValidator scopeValidator;
    private final PsmsSiteCatalog catalog;
    private final Clock clock;

    private final Map<String, StoredEvent> eventsById = new LinkedHashMap<>();
    /** key = taskId|canonicalAreaCode|workPosition -> 生效中的最新高版本工艺围栏信号 */
    private final Map<String, ActiveZoneSignal> latestBySlot = new LinkedHashMap<>();

    public PsmsZoneSignalService(PsmsScopeValidator scopeValidator,
                                 PsmsSiteCatalog catalog,
                                 Clock clock) {
        this.scopeValidator = scopeValidator;
        this.catalog = catalog;
        this.clock = clock;
    }

    public synchronized ZoneSignalResponse receive(ZoneSignalInput input) {
        scopeValidator.verifySiteScope(input.projectId(), input.regionId(), input.siteId());
        scopeValidator.verifyAreaAllowed(input.areaCode());

        String sourceNorm = input.source().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_SOURCES.contains(sourceNorm)) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "未授权的工艺围栏业务信号来源（仅接受工艺侧来源，禁止冒充现场传感器）: " + input.source());
        }
        Instant effectiveInstant = parseTimestamp(input.effectiveAt(), "effectiveAt");

        PsmsSiteCatalog.AreaMapping area = catalog.findByAreaCode(input.areaCode())
                .orElseThrow(() -> ApiException.badRequest("未知的作业区域编码: " + input.areaCode()));
        if (!catalog.supportsWorkPosition(area, input.workPosition())) {
            throw ApiException.unprocessable("工位与区域不匹配（错工位）: areaCode="
                    + input.areaCode() + ", workPosition=" + input.workPosition());
        }

        StoredEvent existing = eventsById.get(input.eventId());
        if (existing != null) {
            if (!existing.input().equals(input)) {
                throw ApiException.conflict("围栏信号事件号已存在且报文内容不一致: " + input.eventId());
            }
            ZoneSignalResponse prev = existing.response();
            return new ZoneSignalResponse(
                    prev.eventId(), prev.source(), prev.taskId(), prev.taskVersion(),
                    prev.areaCode(), prev.canonicalAreaCode(), prev.workPosition(),
                    prev.operation(), prev.effectiveAt(), prev.receivedAt(),
                    prev.applyStatus(), true, false, prev.isolationNote());
        }

        String nowIso = OffsetDateTime.now(clock.withZone(SHANGHAI))
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String slotKey = slotKey(input.taskId(), area.canonicalAreaCode(), input.workPosition());
        ActiveZoneSignal current = latestBySlot.get(slotKey);
        String applyStatus;
        if (current != null && (input.taskVersion() < current.taskVersion()
                || (input.taskVersion() == current.taskVersion() && effectiveInstant.isBefore(current.effectiveAt())))) {
            applyStatus = "IGNORED_STALE_VERSION";
        } else {
            applyStatus = "APPLIED";
            latestBySlot.put(slotKey, new ActiveZoneSignal(
                    input.eventId(),
                    sourceNorm,
                    input.taskId().trim(),
                    input.taskVersion(),
                    area.canonicalAreaCode(),
                    input.workPosition().trim().toUpperCase(Locale.ROOT),
                    input.operation(),
                    effectiveInstant,
                    input.effectiveAt(),
                    nowIso));
        }

        ZoneSignalResponse response = new ZoneSignalResponse(
                input.eventId(),
                sourceNorm,
                input.taskId().trim(),
                input.taskVersion(),
                input.areaCode().trim(),
                area.canonicalAreaCode(),
                input.workPosition().trim(),
                input.operation().name(),
                input.effectiveAt(),
                nowIso,
                applyStatus,
                false,
                false,
                "仅记录工艺侧工位围栏业务意图信号；与场站网关物理检测隔离，不直接联动真实控制回路");
        eventsById.put(input.eventId(), new StoredEvent(input, response));
        return response;
    }

    public synchronized Optional<ActiveZoneSignal> latestFor(String taskId, String canonicalAreaCode, String workPosition) {
        if (taskId == null || canonicalAreaCode == null || workPosition == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(latestBySlot.get(slotKey(taskId, canonicalAreaCode, workPosition)));
    }

    public synchronized List<ZoneSignalResponse> listAll() {
        return eventsById.values().stream().map(StoredEvent::response).toList();
    }

    synchronized void resetForTest() {
        eventsById.clear();
        latestBySlot.clear();
    }

    private static String slotKey(String taskId, String canonicalAreaCode, String workPosition) {
        return taskId.trim() + "|" + canonicalAreaCode.trim().toUpperCase(Locale.ROOT)
                + "|" + workPosition.trim().toUpperCase(Locale.ROOT);
    }

    static Instant parseTimestamp(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("缺少 RFC 3339 时间字段: " + field);
        }
        try {
            return OffsetDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException ex) {
            try {
                return Instant.parse(raw.trim());
            } catch (DateTimeParseException ex2) {
                throw ApiException.badRequest("时间字段须符合 RFC 3339 格式: " + field);
            }
        }
    }
}
