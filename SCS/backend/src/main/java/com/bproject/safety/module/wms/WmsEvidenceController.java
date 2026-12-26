package com.bproject.safety.module.wms;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.module.wms.WmsDtos.Direction;
import com.bproject.safety.module.wms.WmsDtos.SiloCheckKind;
import com.bproject.safety.module.wms.WmsDtos.SiloQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.SteelQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.WmsClientStatusView;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 第四阶段（R4）WMS 只读证据查询与观测诊断接口（严格 GET 只读）。
 *
 * <p>安全边界：
 * <ul>
 *   <li>不入白名单，强制经由现有 {@code SecurityInterceptor} 鉴权与 {@code ScsCentralScope} 多租户校验；</li>
 *   <li>仅暴露 GET 只读接口，绝不创建/续期锁、绝不签发许可、绝不发回调、绝不下发设备控制动作；</li>
 *   <li>未配置或 {@code app.wms-integration.enabled=false} 时 fail-closed 返回 {@code UNKNOWN/WMS_NOT_CONFIGURED}。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/wms")
@Tag(name = "仓储只读证据对接 (R4/WMS)", description = "WMS 第四阶段只读查询客户端状态、证据核验与对账记录（严格只读）")
public class WmsEvidenceController {

    private final WmsIntegrationProperties props;
    private final WmsEvidenceService service;
    private final boolean securityEnabled;

    public WmsEvidenceController(WmsIntegrationProperties props, WmsEvidenceService service) {
        this(props, service, false);
    }

    @Autowired
    public WmsEvidenceController(
            WmsIntegrationProperties props,
            WmsEvidenceService service,
            @Value("${app.security.enabled:true}") boolean securityEnabled) {
        this.props = props;
        this.service = service;
        this.securityEnabled = securityEnabled;
    }

    @GetMapping("/status")
    @Operation(summary = "查看 WMS R4 只读客户端配置就绪态（脱敏，不含密钥与令牌）")
    public WmsClientStatusView status() {
        enforceStationAndTenantScope(currentRequest(), null, null);
        return service.status();
    }

    @GetMapping("/evidence/steel-location")
    @Operation(summary = "只读查询 WMS 钢材货位状态并记录判定（不发许可/不续锁/不下发动作）")
    public WmsEvidenceVerdict checkSteelLocation(
            @RequestParam(value = "project_id", required = false) String projectId,
            @RequestParam(value = "site_id", required = false) String siteId,
            @RequestParam("task_id") String taskId,
            @RequestParam("direction") Direction direction,
            @RequestParam("span_code") String spanCode,
            @RequestParam("location_code") String locationCode,
            @RequestParam(value = "expected_bay_id", required = false) String expectedBayId,
            @RequestParam(value = "expected_batch_id", required = false) String expectedBatchId,
            @RequestParam(value = "expected_lock_id", required = false) String expectedLockId,
            @RequestParam(value = "expected_load_kg", required = false) BigDecimal expectedLoadKg,
            @RequestParam(value = "field_clearance_at", required = false) String fieldClearanceAt,
            @RequestParam(value = "trace_id", required = false) String traceId) {
        enforceStationAndTenantScope(currentRequest(), projectId, siteId);
        Instant clearanceAt = parseOptionalInstant(fieldClearanceAt);
        return service.checkSteelLocation(new SteelQueryRequest(
                props.getProjectId(), props.getSiteId(), taskId, direction, spanCode, locationCode,
                expectedBayId, expectedBatchId, expectedLockId, expectedLoadKg, clearanceAt, traceId));
    }

    @GetMapping("/evidence/silo-metering")
    @Operation(summary = "只读查询 WMS 筒仓料位/称重计量并记录判定（不发许可/不下发动作）")
    public WmsEvidenceVerdict checkSiloMetering(
            @RequestParam(value = "project_id", required = false) String projectId,
            @RequestParam(value = "site_id", required = false) String siteId,
            @RequestParam("task_id") String taskId,
            @RequestParam("direction") Direction direction,
            @RequestParam("silo_id") String siloId,
            @RequestParam(value = "vehicle_id", required = false) String vehicleId,
            @RequestParam(value = "vehicle_trip_id", required = false) String vehicleTripId,
            @RequestParam(value = "check_kind", required = false) SiloCheckKind checkKind,
            @RequestParam(value = "expected_load_kg", required = false) BigDecimal expectedLoadKg,
            @RequestParam(value = "expected_target_qty_kg", required = false) BigDecimal expectedTargetQtyKg,
            @RequestParam(value = "expected_tare_ticket_id", required = false) String expectedTareTicketId,
            @RequestParam(value = "expected_tare_weight_kg", required = false) BigDecimal expectedTareWeightKg,
            @RequestParam(value = "expected_measured_loaded_kg", required = false) BigDecimal expectedMeasuredLoadedKg,
            @RequestParam(value = "expected_gross_ticket_id", required = false) String expectedGrossTicketId,
            @RequestParam(value = "expected_gross_weight_kg", required = false) BigDecimal expectedGrossWeightKg,
            @RequestParam(value = "trace_id", required = false) String traceId) {
        enforceStationAndTenantScope(currentRequest(), projectId, siteId);
        return service.checkSiloMetering(new SiloQueryRequest(
                props.getProjectId(), props.getSiteId(), taskId, direction, siloId, vehicleId, vehicleTripId,
                checkKind, expectedLoadKg, expectedTargetQtyKg, expectedTareTicketId,
                expectedTareWeightKg, expectedMeasuredLoadedKg, expectedGrossTicketId,
                expectedGrossWeightKg, traceId));
    }

    @GetMapping("/verdicts")
    @Operation(summary = "查看近期 WMS 只读证据对账判定记录（脱敏）")
    public List<WmsEvidenceVerdict> recentVerdicts(
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "task_id", required = false) String taskId) {
        enforceStationAndTenantScope(currentRequest(), null, null);
        return service.recentVerdicts(limit, taskId);
    }

    /**
     * 场站归属与多租户三元组硬校验（fail-closed）：
     * <ol>
     *   <li>配置三元组 {@code (projectId, regionId, siteId)} 必须完整；</li>
     *   <li>调用方显式传入的 {@code project_id} / {@code site_id} 必须与配置场站精确一致，否则 403 且绝不落库/入台账；</li>
     *   <li>校验中央多租户上下文：开启安全鉴权且 {@code ctx == null} 时仅放行原生 SSO 显式非只读平台管理员，其余一律 403；
     *       {@code SCOPED} 模式须精确命中 {@code (projectId, regionId, "SCS")} 全三元组。</li>
     * </ol>
     */
    private void enforceStationAndTenantScope(
            HttpServletRequest request, String requestedProjectId, String requestedSiteId) {
        String configuredProject = trimToEmpty(props.getProjectId());
        String configuredRegion = trimToEmpty(props.getRegionId());
        String configuredSite = trimToEmpty(props.getSiteId());
        if (configuredProject.isEmpty() || configuredRegion.isEmpty() || configuredSite.isEmpty()) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "WMS 场站归属配置（projectId/regionId/siteId）不完整，拒绝访问");
        }
        if (requestedProjectId != null && !requestedProjectId.isBlank()
                && !configuredProject.equals(requestedProjectId.trim())) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "请求 project_id 与当前场站归属不符，拒绝访问");
        }
        if (requestedSiteId != null && !requestedSiteId.isBlank()
                && !configuredSite.equals(requestedSiteId.trim())) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "请求 site_id 与当前场站归属不符，拒绝访问");
        }

        UserContext ctx = ScsCentralScope.current();
        if (ctx == null) {
            if (!securityEnabled) {
                return;
            }
            if (request != null
                    && request.getAttribute("SCS_ACTOR") instanceof ScsLocalPolicy.Actor actor
                    && actor.admin()
                    && !actor.readOnly()) {
                return;
            }
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "缺少有效多租户上下文，拒绝访问场站 WMS 只读证据接口");
        }
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "当前账号无项目访问范围");
        }
        if (ctx.scopeMode() == ScopeSql.Mode.GLOBAL) {
            return;
        }
        boolean matched = ctx.scopeMode() == ScopeSql.Mode.SCOPED
                && ctx.activeScope() != null
                && ctx.activeScope().stream().anyMatch(t -> t != null
                        && configuredProject.equals(t.projectId())
                        && configuredRegion.equals(t.regionId())
                        && "SCS".equals(t.subsystemCode()));
        if (!matched) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH,
                    "目标场站不在当前多租户授权范围内");
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest() : null;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static Instant parseOptionalInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw ApiException.badRequest("field_clearance_at 必须是合法的 ISO-8601 UTC 时间");
        }
    }
}
