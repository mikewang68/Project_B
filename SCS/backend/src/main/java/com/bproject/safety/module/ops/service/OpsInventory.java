package com.bproject.safety.module.ops.service;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsDatabaseSchemas;
import com.bproject.safety.config.ScsScopedJdbcTemplate;
import com.bproject.safety.config.ScsScopedReferenceData;
import com.bproject.safety.config.ScsScopedSql;
import com.bproject.safety.infrastructure.database.DatabaseProbe;
import com.bproject.safety.infrastructure.health.ProbeResult;
import com.bproject.safety.infrastructure.mqtt.CorefluxMqttGateway;
import com.bproject.safety.module.ai.model.CameraInfo;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.collision.model.DemoCollisionDevice;
import com.bproject.safety.module.collision.model.SensorHealth;
import com.bproject.safety.module.collision.repository.CollisionRepository;
import com.bproject.safety.module.collision.repository.InMemoryCollisionRepository;
import com.bproject.safety.module.ops.model.DemoEdgeNode;
import com.bproject.safety.module.ops.model.EdgeNodeStatuses;
import com.bproject.safety.module.ops.repository.EdgeNodeRepository;
import com.bproject.safety.module.ops.repository.InMemoryEdgeNodeRepository;
import com.bproject.safety.module.platform.AiModelProxyClient;
import com.bproject.safety.module.platform.SysAiRuntimeClient;
import com.bproject.safety.module.platform.SysEffectiveConfigClient;
import com.bproject.safety.module.platform.SysTaskEventReporter;
import com.bproject.safety.module.psms.PsmsActiveOrderService;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ActiveOrdersBoardSnapshot;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.OutboxItemView;
import com.bproject.safety.module.psms.PsmsIntegrationProperties;
import com.bproject.safety.module.psms.PsmsRevocationOutboxService;
import com.bproject.safety.module.wms.WmsDtos.WmsClientStatusView;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import com.bproject.safety.module.wms.WmsEvidenceService;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import com.bproject.safety.support.masterdata.DemoMasterData;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 运维设备与关键接口健康台账（双模统一投影）。
 *
 * <ul>
 *   <li><strong>本地 Demo 模式（{@code app.demo.seed-enabled=true} 调用 {@link #reset()} 后）</strong>：
 *       保留 60 台模拟感知设备与 6 条模拟链路，兼容本地离线演示与既有回归测试。</li>
 *   <li><strong>生产/无种子模式（{@code app.demo.seed-enabled=false}，未灌种）</strong>：
 *       动态只读投影当前租户作用域内真实可见的 {@link CollisionRepository} 设备、摄像头台账
 *       （{@code device_camera} / {@link AiEventService}）与 {@link EdgeNodeRepository} 节点，以及
 *       openGauss / Coreflux MQTT / SYS（分层配置与任务上报）/ PSMS / WMS 真实客户端与基础设施的
 *       非阻塞只读健康快照（绝不在 GET 列表请求中发起慢外呼，未启用模块如实标 {@code disabled}）。</li>
 * </ul>
 *
 * <p>严格遵守 ★1.3.1 / ★9.3.2 业务管控边界：全部设备与接口表述均为只读监视口径，不涉及任何 PLC 控制或急停指令。</p>
 */
@Component
public class OpsInventory {
    private static final Logger log = LoggerFactory.getLogger(OpsInventory.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 设备状态：online / degraded / offline / fault。 */
    public static final String ONLINE = "online";
    public static final String DEGRADED = "degraded";
    public static final String OFFLINE = "offline";
    public static final String FAULT = "fault";

    /** 接口状态：normal / degraded / fault / disabled。 */
    public static final String IF_NORMAL = "normal";
    public static final String IF_DEGRADED = "degraded";
    public static final String IF_FAULT = "fault";
    public static final String IF_DISABLED = "disabled";

    @Autowired(required = false)
    private ScsScopedReferenceData centralReferences;
    @Autowired(required = false)
    private CollisionRepository collisionRepository;
    @Autowired(required = false)
    private EdgeNodeRepository edgeNodeRepository;
    @Autowired(required = false)
    private AiEventService aiEventService;
    @Autowired(required = false)
    private NamedParameterJdbcTemplate rawJdbcTemplate;
    @Autowired(required = false)
    private DemoMasterData masterData;
    @Autowired(required = false)
    private DataSource dataSource;
    @Autowired(required = false)
    private DatabaseProbe databaseProbe;
    @Autowired(required = false)
    private CorefluxMqttGateway corefluxMqttGateway;
    @Autowired(required = false)
    private SysEffectiveConfigClient sysEffectiveConfigClient;
    @Autowired(required = false)
    private SysTaskEventReporter sysTaskEventReporter;
    @Autowired(required = false)
    private PsmsIntegrationProperties psmsIntegrationProperties;
    @Autowired(required = false)
    private PsmsActiveOrderService psmsActiveOrderService;
    @Autowired(required = false)
    private PsmsRevocationOutboxService psmsRevocationOutboxService;
    @Autowired(required = false)
    private WmsEvidenceService wmsEvidenceService;
    @Autowired(required = false)
    private SysAiRuntimeClient sysAiRuntimeClient;
    @Autowired(required = false)
    private AiModelProxyClient aiModelProxyClient;

    private final Map<String, OpsDevice> devices = new LinkedHashMap<>();
    private final Map<String, OpsInterface> interfaces = new LinkedHashMap<>();
    private final Clock clock;
    private final DemoDeviceMasterData deviceMasterData;
    private volatile boolean demoSeeded = false;
    private volatile NamedParameterJdbcTemplate cachedScopedJdbc;
    private volatile NamedParameterJdbcTemplate cachedScopedSource;

    @Autowired
    public OpsInventory(Clock clock, DemoDeviceMasterData deviceMasterData) {
        this.clock = clock;
        this.deviceMasterData = deviceMasterData;
        // 不在构造器隐式灌种；由 DemoSeedInitializer 在 app.demo.seed-enabled=true 时统一初始化。
    }

    public record OpsDevice(String id, String name, String type, String category, String area,
                            String edgeNodeId, String status, OffsetDateTime lastSeen,
                            Integer latencyMs, Integer health, String issue) {
        public OpsDevice withStatus(String status, String issue, OffsetDateTime lastSeen) {
            return new OpsDevice(id, name, type, category, area, edgeNodeId, status, lastSeen,
                    latencyMs, health, issue);
        }
    }

    public record OpsInterface(String id, String name, String type, String status, Integer latencyMs,
                               Double successRate, OffsetDateTime lastCheck, String message) {
        public OpsInterface with(String status, Integer latencyMs, Double successRate,
                                 OffsetDateTime lastCheck, String message) {
            return new OpsInterface(id, name, type, status, latencyMs, successRate, lastCheck, message);
        }
    }

    public boolean isDemoSeeded() {
        return demoSeeded;
    }

    public synchronized List<OpsDevice> devices() {
        if (!demoSeeded) {
            return projectLiveDevices();
        }
        var result = devices.values().stream().sorted(Comparator.comparing(d -> d.id)).toList();
        if (ScsCentralScope.current() != null) {
            return centralReferences == null
                    ? List.of()
                    : centralReferences.visible(ScsCentralScope.Root.EDGE_NODE, result, OpsDevice::edgeNodeId);
        }
        return result;
    }

    public synchronized Optional<OpsDevice> device(String id) {
        return devices().stream().filter(d -> d.id().equals(id)).findFirst();
    }

    public synchronized OpsDevice saveDevice(OpsDevice device) {
        if (!demoSeeded) {
            throw ApiException.conflict("生产只读监视模式不支持修改模拟设备台账（★1.3.1）");
        }
        if (ScsCentralScope.current() != null) {
            ScsCentralScope.writeScope();
            if (device(device.id()).isEmpty()) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "设备不存在或不在授权范围");
            }
        }
        devices.put(device.id(), device);
        return device;
    }

    public synchronized List<OpsInterface> interfaces() {
        if (!demoSeeded) {
            return projectLiveInterfaces();
        }
        return new ArrayList<>(interfaces.values());
    }

    public synchronized void reset() {
        devices.clear();
        interfaces.clear();
        demoSeeded = true;
        seed();
    }

    /** 切换回无种子生产实时投影态（供单测与环境切换使用）。 */
    public synchronized void resetToLiveProjection() {
        devices.clear();
        interfaces.clear();
        demoSeeded = false;
    }

    // ==================== 生产无种子模式：真实设备只读投影（严格多租户隔离） ====================

    private List<OpsDevice> projectLiveDevices() {
        UserContext ctx = ScsCentralScope.current();
        if (isScopeDeniedOrEmpty(ctx)) {
            return List.of();
        }

        Map<String, OpsDevice> projected = new LinkedHashMap<>();
        Map<String, String> areaToEdgeId = new LinkedHashMap<>();

        // 1. 边缘采集节点台账（JdbcEdgeNodeRepository 经 ScsScopedJdbcTemplate 自动租户隔离）
        for (DemoEdgeNode node : loadVisibleEdgeNodes(ctx)) {
            if (node == null || isBlank(node.id)) {
                continue;
            }
            String area = safeText(node.area);
            if (!area.isEmpty()) {
                areaToEdgeId.putIfAbsent(area, node.id);
            }
            String status = mapEdgeNodeStatus(node);
            String issue = buildEdgeNodeIssue(node, status);
            projected.put(node.id, new OpsDevice(
                    node.id,
                    isBlank(node.name) ? node.id : node.name,
                    "边缘采集节点",
                    "边缘监视",
                    area,
                    node.id,
                    status,
                    node.lastHeartbeat,
                    node.latencyMs,
                    healthScoreFor(status),
                    issue));
        }

        // 2. 摄像头台账：优先直读当前租户隔离的 device_camera 表；非 DB 本地模式回退 AiEventService.cameras()
        List<OpsDevice> dbCameras = loadScopedCamerasFromDb(areaToEdgeId);
        if (dbCameras != null) {
            for (OpsDevice cam : dbCameras) {
                projected.putIfAbsent(cam.id(), cam);
            }
        } else if (aiEventService != null) {
            for (CameraInfo cam : aiEventService.cameras()) {
                if (cam == null || isBlank(cam.cameraId())) {
                    continue;
                }
                String area = safeText(cam.area());
                String status = mapCameraInfoStatus(cam);
                String issue = buildCameraInfoIssue(cam, status);
                int health = ONLINE.equals(status)
                        ? Math.max(70, Math.min(100, (int) Math.round(cam.quality() * 100)))
                        : healthScoreFor(status);
                projected.putIfAbsent(cam.cameraId(), new OpsDevice(
                        cam.cameraId(),
                        isBlank(cam.name()) ? cam.cameraId() : cam.name(),
                        "摄像头",
                        "视频感知",
                        area,
                        areaToEdgeId.getOrDefault(area, "PLATFORM"),
                        status,
                        parseOffsetDateTime(cam.lastUpdated()),
                        null,
                        health,
                        issue));
            }
        }

        // 3. 防碰撞/作业监视设备台账（JdbcCollisionRepository 经 ScsScopedJdbcTemplate 自动租户隔离）
        for (DemoCollisionDevice dev : loadVisibleCollisionDevices(ctx)) {
            if (dev == null || dev.isDeleted || isBlank(dev.id) || dev.id.startsWith("SIM-")) {
                continue;
            }
            String area = safeText(dev.area);
            String type = (dev.type != null && dev.type.contains("雷达")) ? "雷达" : "防碰撞监视设备";
            String status = mapCollisionDeviceStatus(dev);
            String issue = buildCollisionDeviceIssue(dev, status);
            projected.putIfAbsent(dev.id, new OpsDevice(
                    dev.id,
                    isBlank(dev.name) ? dev.id : dev.name,
                    type,
                    "防碰撞监视",
                    area,
                    areaToEdgeId.getOrDefault(area, "PLATFORM"),
                    status,
                    parseOffsetDateTime(dev.lastUpdated),
                    null,
                    healthScoreFor(status),
                    issue));
        }

        return projected.values().stream()
                .sorted(Comparator.comparing(OpsDevice::id))
                .toList();
    }

    private List<DemoEdgeNode> loadVisibleEdgeNodes(UserContext ctx) {
        if (edgeNodeRepository == null) {
            return List.of();
        }
        List<DemoEdgeNode> all = edgeNodeRepository.findAll();
        if (edgeNodeRepository instanceof InMemoryEdgeNodeRepository && ctx != null && !ctx.global()) {
            return centralReferences == null
                    ? List.of()
                    : centralReferences.visible(ScsCentralScope.Root.EDGE_NODE, all, n -> n.id);
        }
        return all;
    }

    private List<DemoCollisionDevice> loadVisibleCollisionDevices(UserContext ctx) {
        if (collisionRepository == null) {
            return List.of();
        }
        List<DemoCollisionDevice> all = collisionRepository.findAll();
        if (collisionRepository instanceof InMemoryCollisionRepository && ctx != null && !ctx.global()) {
            return centralReferences == null
                    ? List.of()
                    : centralReferences.visible(ScsCentralScope.Root.COLLISION, all, d -> d.id);
        }
        return all;
    }

    /**
     * 通过租户隔离 SQL 读取 {@code device_camera} 真实台账。
     * 返回 {@code null} 表示未配置数据库或当前环境无该物理表，调用方可平滑回退 {@link AiEventService#cameras()}；
     * 若表存在且当前租户下确为 0 台摄像头，返回空列表（绝不回退演示摄像头造成跨租户泄漏）。
     */
    private List<OpsDevice> loadScopedCamerasFromDb(Map<String, String> areaToEdgeId) {
        if (rawJdbcTemplate == null) {
            return null;
        }
        String table = ScsDatabaseSchemas.legacyTable("device_camera");
        String fullSql = "SELECT camera_code, camera_name, area_code, health_code, assigned_edge_code,"
                + " last_heartbeat_at, updated_at FROM " + table
                + " WHERE COALESCE(is_deleted, false) = false ORDER BY camera_code ASC LIMIT 500";
        try {
            return queryCameraRows(fullSql, true, areaToEdgeId);
        } catch (DataAccessException fullEx) {
            String minimalSql = "SELECT camera_code, camera_name, area_code, health_code FROM " + table
                    + " WHERE COALESCE(is_deleted, false) = false ORDER BY camera_code ASC LIMIT 500";
            try {
                return queryCameraRows(minimalSql, false, areaToEdgeId);
            } catch (DataAccessException minimalEx) {
                log.debug("device_camera 台账表不可用，将按只读回退口径处理: {}", minimalEx.getMessage());
                return null;
            }
        }
    }

    private List<OpsDevice> queryCameraRows(String sql, boolean extendedColumns, Map<String, String> areaToEdgeId) {
        NamedParameterJdbcTemplate executor = resolveScopedJdbc();
        String effectiveSql = (executor instanceof ScsScopedJdbcTemplate)
                ? sql
                : ScsScopedSql.apply(ScsDatabaseSchemas.qualifyLegacySql(sql), ScsCentralScope.current());
        return executor.query(effectiveSql, Map.of(), (rs, rowNum) -> {
            String code = rs.getString("camera_code");
            String name = rs.getString("camera_name");
            String areaCode = rs.getString("area_code");
            String healthCode = rs.getString("health_code");
            String assignedEdge = extendedColumns ? rs.getString("assigned_edge_code") : null;
            Timestamp hbTs = extendedColumns ? rs.getTimestamp("last_heartbeat_at") : null;
            Timestamp updTs = extendedColumns ? rs.getTimestamp("updated_at") : null;
            Timestamp effectiveTs = hbTs != null ? hbTs : updTs;
            OffsetDateTime lastSeen = effectiveTs == null ? null
                    : effectiveTs.toInstant().atZone(ZONE).toOffsetDateTime();
            String areaName = resolveAreaName(areaCode);
            String status = mapDbCameraHealth(healthCode);
            String issue = switch (status) {
                case OFFLINE -> "摄像头离线（只读监视）";
                case FAULT -> "摄像头视频采集异常（只读监视）";
                case DEGRADED -> "摄像头画面质量降级（只读监视）";
                default -> null;
            };
            String edgeId = !isBlank(assignedEdge) ? assignedEdge.trim() : areaToEdgeId.getOrDefault(areaName, "PLATFORM");
            return new OpsDevice(
                    code,
                    isBlank(name) ? code : name,
                    "摄像头",
                    "视频感知",
                    areaName,
                    edgeId,
                    status,
                    lastSeen,
                    null,
                    healthScoreFor(status),
                    issue);
        });
    }

    private NamedParameterJdbcTemplate resolveScopedJdbc() {
        NamedParameterJdbcTemplate raw = this.rawJdbcTemplate;
        if (raw == null) {
            return null;
        }
        if (raw == cachedScopedSource && cachedScopedJdbc != null) {
            return cachedScopedJdbc;
        }
        NamedParameterJdbcTemplate resolved = raw.getJdbcTemplate() != null
                ? new ScsScopedJdbcTemplate(raw)
                : raw;
        this.cachedScopedSource = raw;
        this.cachedScopedJdbc = resolved;
        return resolved;
    }

    // ==================== 生产无种子模式：真实客户端与基础设施只读接口健康投影 ====================

    private List<OpsInterface> projectLiveInterfaces() {
        UserContext ctx = ScsCentralScope.current();
        if (isScopeDeniedOrEmpty(ctx)) {
            return List.of();
        }
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        List<OpsInterface> list = new ArrayList<>(7);
        list.add(projectDatabaseInterface(now));
        list.add(projectCorefluxInterface(now));
        list.add(projectSysConfigInterface());
        list.add(projectSysTaskEventsInterface());
        list.add(projectPsmsInterface());
        list.add(projectWmsInterface());
        list.add(projectAiModelProxyInterface());
        return List.copyOf(list);
    }

    // lastCheck 只填真实发生过的检查：从未检查过或未启用时留空，不用当前时间冒充；
    // 只有状态本身就是本次请求现读的（连接池、MQTT 客户端）才填 now。
    // successRate 只填按真实次数算出来的比例：只知道“通 / 不通”的接口（数据库、MQTT、PSMS）和还没有记录的接口留空。

    private OpsInterface projectDatabaseInterface(OffsetDateTime now) {
        if (databaseProbe != null) {
            DatabaseProbe.ProbeSnapshot snap = databaseProbe.lastSnapshot();
            if (snap != null && snap.result() != null) {
                OffsetDateTime checkedAt = toZone(snap.checkedAt());
                int latency = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, snap.latencyMs()));
                if (snap.result().status() == ProbeResult.Status.UP) {
                    return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                            IF_NORMAL, latency, null, checkedAt, "openGauss 数据库只读探针正常");
                }
                if (snap.result().status() == ProbeResult.Status.DISABLED) {
                    return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                            IF_DISABLED, null, null, checkedAt, "数据库探针未启用");
                }
                return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                        IF_FAULT, latency, null, checkedAt,
                        "openGauss 连接异常：" + clip(snap.result().detail(), 120));
            }
        }
        if (dataSource instanceof HikariDataSource hikari) {
            if (hikari.isClosed()) {
                return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                        IF_FAULT, null, null, now, "数据库连接池已关闭");
            }
            var poolMx = hikari.getHikariPoolMXBean();
            if (poolMx != null && poolMx.getTotalConnections() > 0) {
                return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                        IF_NORMAL, null, null, now,
                        "连接池就绪（总连接 " + poolMx.getTotalConnections() + " / 空闲 " + poolMx.getIdleConnections() + "）");
            }
            return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                    IF_DEGRADED, null, null, null, "连接池尚未建立活跃连接，等待探针核验");
        }
        if (dataSource != null) {
            return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                    IF_DEGRADED, null, null, null, "数据源已装配，等待首次探针核验");
        }
        return new OpsInterface("IF-DB", "openGauss 业务台账数据库", "数据底座",
                IF_DISABLED, null, null, null, "未配置 openGauss 数据源");
    }

    private OpsInterface projectCorefluxInterface(OffsetDateTime now) {
        if (corefluxMqttGateway == null || !corefluxMqttGateway.isEnabled()) {
            return new OpsInterface("IF-MQTT", "Coreflux MQTT 实时事件总线", "实时总线",
                    IF_DISABLED, null, null, null, "Coreflux MQTT 未启用（app.coreflux.enabled=false）");
        }
        Map<String, Object> snap = corefluxMqttGateway.statusSnapshot();
        int topicCount = snap.get("subscribedTopics") instanceof List<?> l ? l.size() : 0;
        long published = snap.get("publishedCount") instanceof Number n ? n.longValue() : 0L;
        long received = snap.get("receivedCount") instanceof Number n ? n.longValue() : 0L;
        if (corefluxMqttGateway.isConnected()) {
            return new OpsInterface("IF-MQTT", "Coreflux MQTT 实时事件总线", "实时总线",
                    IF_NORMAL, null, null, now,
                    "实时事件总线已连接（订阅 " + topicCount + " 个主题，收 " + received + " / 发 " + published + "）");
        }
        return new OpsInterface("IF-MQTT", "Coreflux MQTT 实时事件总线", "实时总线",
                IF_FAULT, null, null, now,
                "Coreflux MQTT 未连接：" + clip(corefluxMqttGateway.lastErrorOrDefault("等待后台重连"), 120));
    }

    private OpsInterface projectSysConfigInterface() {
        if (sysEffectiveConfigClient == null || !sysEffectiveConfigClient.isConfigured()) {
            return new OpsInterface("IF-SYS-CFG", "SYS 分层配置只读同步", "平台配置",
                    IF_DISABLED, null, null, null, "未配置 SYS 配置中心地址，当前使用本地默认参数");
        }
        SysEffectiveConfigClient.HealthSnapshot snap = sysEffectiveConfigClient.healthSnapshot();
        Integer latency = snap.lastLatencyMs() == null ? null : (int) Math.min(Integer.MAX_VALUE, snap.lastLatencyMs());
        OffsetDateTime checked = toZone(snap.lastCheckedAt());
        int totalTracked = snap.positiveScopes() + snap.degradedScopes() + snap.failedScopes();
        if (totalTracked == 0) {
            return new OpsInterface("IF-SYS-CFG", "SYS 分层配置只读同步", "平台配置",
                    IF_DEGRADED, latency, null, checked, "已配置 SYS 地址，等待首次只读配置拉取");
        }
        Double rate = successRate(snap.positiveScopes(), totalTracked);
        if (snap.failedScopes() > 0 && snap.positiveScopes() == 0 && snap.degradedScopes() == 0) {
            return new OpsInterface("IF-SYS-CFG", "SYS 分层配置只读同步", "平台配置",
                    IF_FAULT, latency, rate, checked, "SYS 配置只读拉取失败，当前回退本地默认参数");
        }
        if (snap.degradedScopes() > 0 || snap.failedScopes() > 0) {
            return new OpsInterface("IF-SYS-CFG", "SYS 分层配置只读同步", "平台配置",
                    IF_DEGRADED, latency, rate, checked,
                    "SYS 配置同步降级（正常 " + snap.positiveScopes() + " / 降级保底 " + snap.degradedScopes()
                            + " / 失败 " + snap.failedScopes() + "）");
        }
        return new OpsInterface("IF-SYS-CFG", "SYS 分层配置只读同步", "平台配置",
                IF_NORMAL, latency, rate, checked,
                "SYS 分层配置只读缓存正常（已缓存 " + snap.positiveScopes() + " 个作用域）");
    }

    private OpsInterface projectSysTaskEventsInterface() {
        if (sysTaskEventReporter == null || !sysTaskEventReporter.isEnabled()) {
            return new OpsInterface("IF-SYS-LOG", "SYS 任务事件异步上报", "平台日志",
                    IF_DISABLED, null, null, null, "SYS 任务事件上报未启用或未配置目标地址");
        }
        long sent = sysTaskEventReporter.sentEventCount();
        int pending = sysTaskEventReporter.pendingCount();
        long dropped = sysTaskEventReporter.droppedEventCount();
        long failedBatches = sysTaskEventReporter.failedBatchCount();
        long okBatches = sysTaskEventReporter.succeededBatchCount();
        Integer latency = sysTaskEventReporter.lastLatencyMs() == null
                ? null : (int) Math.min(Integer.MAX_VALUE, sysTaskEventReporter.lastLatencyMs());
        OffsetDateTime checked = toZone(sysTaskEventReporter.lastAttemptAt());
        Double rate = successRate(okBatches, okBatches + failedBatches);
        if (dropped > 0 || (failedBatches > 0 && okBatches == 0)) {
            return new OpsInterface("IF-SYS-LOG", "SYS 任务事件异步上报", "平台日志",
                    IF_FAULT, latency, rate, checked,
                    "异步上报异常（已报 " + sent + " 条，待发 " + pending + " 条，失败批次 " + failedBatches + "，丢弃 " + dropped + "）");
        }
        if (failedBatches > 0) {
            return new OpsInterface("IF-SYS-LOG", "SYS 任务事件异步上报", "平台日志",
                    IF_DEGRADED, latency, rate, checked,
                    "异步上报存在历史失败批次（已报 " + sent + " 条，待发 " + pending + " 条，失败批次 " + failedBatches + "）");
        }
        return new OpsInterface("IF-SYS-LOG", "SYS 任务事件异步上报", "平台日志",
                IF_NORMAL, latency, rate, checked,
                "异步事件上报通道正常（已报 " + sent + " 条，队列待发 " + pending + " 条）");
    }

    private OpsInterface projectPsmsInterface() {
        boolean enabled = psmsIntegrationProperties != null && psmsIntegrationProperties.isEnabled();
        if (!enabled) {
            return new OpsInterface("IF-PSMS", "PSMS 工艺只读与许可联锁对接", "外部联调",
                    IF_DISABLED, null, null, null, "PSMS 工艺对接未启用（app.psms-integration.enabled=false）");
        }
        ActiveOrdersBoardSnapshot snap = psmsActiveOrderService == null ? null : psmsActiveOrderService.currentSnapshot();
        List<OutboxItemView> unconfirmed = psmsRevocationOutboxService == null
                ? List.of() : psmsRevocationOutboxService.listUnconfirmed();
        long escalated = unconfirmed.stream().filter(i -> "ESCALATED".equals(i.deliveryState())).count();
        String connStatus = snap == null ? "NOT_SYNCED" : safeText(snap.connectionStatus());
        OffsetDateTime lastSync = snap == null ? null : parseOffsetDateTime(snap.syncedAt());
        if (escalated > 0
                || "DISCONNECTED".equals(connStatus)
                || "FORBIDDEN".equals(connStatus)
                || "CONFIG_REJECTED".equals(connStatus)
                || "UPSTREAM_ERROR".equals(connStatus)
                || "INVALID_RESPONSE".equals(connStatus)) {
            return new OpsInterface("IF-PSMS", "PSMS 工艺只读与许可联锁对接", "外部联调",
                    IF_FAULT, null, null, lastSync,
                    "PSMS 通道异常（状态=" + connStatus + "，待核实超时撤销回执 " + escalated + " 条）");
        }
        if ("CONNECTED".equals(connStatus)) {
            int activeCount = snap.activeOrders() == null ? 0 : snap.activeOrders().size();
            if (!unconfirmed.isEmpty()) {
                return new OpsInterface("IF-PSMS", "PSMS 工艺只读与许可联锁对接", "外部联调",
                        IF_DEGRADED, null, null, lastSync,
                        "PSMS 只读工单已同步（在制 " + activeCount + " 笔），另有 " + unconfirmed.size() + " 条撤销回执待确认");
            }
            return new OpsInterface("IF-PSMS", "PSMS 工艺只读与许可联锁对接", "外部联调",
                    IF_NORMAL, null, null, lastSync,
                    "PSMS 工艺只读同步与许可联锁通道正常（在制工单 " + activeCount + " 笔）");
        }
        return new OpsInterface("IF-PSMS", "PSMS 工艺只读与许可联锁对接", "外部联调",
                IF_DEGRADED, null, null, lastSync, "PSMS 对接已启用，尚未执行首次在制工单只读同步");
    }

    private OpsInterface projectWmsInterface() {
        if (wmsEvidenceService == null) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_DISABLED, null, null, null, "WMS 只读证据接口未启用");
        }
        WmsClientStatusView status = wmsEvidenceService.status();
        if (!status.enabled()) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_DISABLED, null, null, null, "WMS 只读证据接口未启用（app.wms-integration.enabled=false）");
        }
        if (!status.configured()) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_DEGRADED, null, null, null,
                    "WMS 已启用但配置未就绪：" + clip(status.configurationIssue(), 120));
        }
        List<WmsEvidenceVerdict> recent = wmsEvidenceService.recentVerdicts(20, null);
        if (recent.isEmpty()) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_NORMAL, null, null, null,
                    "WMS 只读证据接口配置就绪（纯只读查询，累计对账 " + status.recordedVerdicts() + " 条）");
        }
        long okCount = recent.stream()
                .filter(v -> v.httpStatus() != null && v.httpStatus() >= 200 && v.httpStatus() < 300)
                .count();
        WmsEvidenceVerdict latest = recent.get(0);
        Integer latency = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, latest.latencyMs()));
        OffsetDateTime lastCheck = parseInstantToZone(latest.evaluatedAtUtc());
        Double rate = successRate(okCount, recent.size());
        if (okCount == recent.size()) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_NORMAL, latency, rate, lastCheck,
                    "WMS 只读证据通道正常（近 " + recent.size() + " 次只读对账全部连通）");
        }
        if (okCount > 0) {
            return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                    IF_DEGRADED, latency, rate, lastCheck,
                    "WMS 只读证据通道部分失败（近 " + recent.size() + " 次成功 " + okCount + " 次）");
        }
        return new OpsInterface("IF-WMS", "WMS 仓储只读证据接口", "外部联调",
                IF_FAULT, latency, rate, lastCheck,
                "WMS 只读证据通道连续不可达（最近原因：" + safeText(latest.reasonCode()) + "）");
    }

    private OpsInterface projectAiModelProxyInterface() {
        if (sysAiRuntimeClient == null || !sysAiRuntimeClient.isConfigured()) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_DISABLED, null, null, null, "平台大模型热同步未启用或未配置 SYS 服务参数");
        }
        SysAiRuntimeClient.AiRuntimeStatus rt = sysAiRuntimeClient.status();
        AiModelProxyClient.CallHealthSnapshot callSnap =
                aiModelProxyClient == null ? null : aiModelProxyClient.callHealthSnapshot();
        long syncTotal = rt.syncSuccessCount() + rt.syncFailureCount();
        Double syncRate = successRate(rt.syncSuccessCount(), syncTotal);
        Integer syncLatency = rt.lastLatencyMs() == null
                ? null : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, rt.lastLatencyMs()));
        OffsetDateTime syncChecked = toZone(rt.lastCheckedAt());

        if (rt.lastCheckedAt() == null && rt.version() == 0L) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_DEGRADED, null, null, null, "已配置 SYS 热同步，等待首次拉取大模型运行时配置");
        }
        if (rt.version() == 0L && rt.syncFailureCount() > 0 && rt.syncSuccessCount() == 0) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_FAULT, syncLatency, syncRate, syncChecked,
                    "SYS 大模型运行时同步失败：" + clip(rt.lastError(), 100));
        }
        if (!rt.enabled()) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_DISABLED, null, null, null,
                    "SYS 运行时配置已停用平台大模型（v" + rt.version() + "）");
        }
        if (!rt.ready()) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_DEGRADED, syncLatency, syncRate, syncChecked,
                    "SYS 大模型运行时配置不完整（v" + rt.version() + "，缺少有效地址/模型/密钥）");
        }

        String modelTag = safeText(rt.model()) + " · v" + rt.version();
        boolean cacheFallback = SysAiRuntimeClient.SOURCE_CACHE.equals(rt.source());
        if (callSnap != null && callSnap.totalCalls() > 0) {
            Integer latency = callSnap.lastCallLatencyMs() == null
                    ? syncLatency : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, callSnap.lastCallLatencyMs()));
            Double rate = successRate(callSnap.successCalls(), callSnap.totalCalls());
            OffsetDateTime checked = callSnap.lastCallAt() != null ? toZone(callSnap.lastCallAt()) : syncChecked;
            if (callSnap.circuitOpen() || (callSnap.failedCalls() > 0 && callSnap.successCalls() == 0)) {
                return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                        IF_FAULT, latency, rate, checked,
                        "大模型代理调用异常（" + modelTag + "）：" + clip(callSnap.lastCallError(), 100));
            }
            if (cacheFallback || "ERROR".equals(callSnap.lastCallStatus())) {
                String msg = cacheFallback
                        ? "SYS 同步降级保底（缓存 " + modelTag + "，累计调用 " + callSnap.totalCalls() + " 次）"
                        : "大模型代理近期调用存在失败（" + modelTag + "，成功 "
                                + callSnap.successCalls() + "/" + callSnap.totalCalls() + "）";
                return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                        IF_DEGRADED, latency, rate, checked, msg);
            }
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_NORMAL, latency, rate, checked,
                    "大模型代理就绪（" + modelTag + "，只读辅助已调用 " + callSnap.totalCalls() + " 次）");
        }

        if (cacheFallback) {
            return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                    IF_DEGRADED, syncLatency, syncRate, syncChecked,
                    "SYS 热同步降级保底（缓存 " + modelTag + "，最近原因：" + clip(rt.lastError(), 80) + "）");
        }
        return new OpsInterface("IF-AI-PROXY", "平台统一大模型代理（只读辅助）", "智能辅助",
                IF_NORMAL, syncLatency, syncRate, syncChecked,
                "大模型代理热同步就绪（" + modelTag + " · 仅只读辅助）");
    }

    // ==================== 本地 Demo 种子（仅 app.demo.seed-enabled=true） ====================

    private void seed() {
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZONE));
        String[] nodes = {"EDGE-01", "EDGE-02", "EDGE-03", "EDGE-04"};
        String[] areas = {"装卸区 A", "车辆通道", "翻箱机区", "龙门吊作业区"};
        addDevices("CAM", "摄像头", "视频感知", 24, nodes, areas, now);
        addDevices("RAD", "雷达", "测距感知", 8, nodes, areas, now);
        addDevices("LOC", "定位基站", "人员定位", 12, nodes, areas, now);
        addDevices("PLC", "设备状态回读节点", "状态监视", 6, nodes, areas, now);
        addDevices("ALM", "声光报警器", "现场示警", 10, nodes, areas, now);

        putInterface(new OpsInterface("IF-SCHED", "规则下发链路", "规则引擎", IF_NORMAL, 36, 99.98, now, "最近下发成功"));
        putInterface(new OpsInterface("IF-DATA", "现场数据上报", "数据通道", IF_NORMAL, 42, 99.95, now, "数据上报正常"));
        putInterface(new OpsInterface("IF-TWIN", "数字孪生同步", "孪生服务", IF_NORMAL, 58, 99.90, now, "孪生数据同步正常"));
        putInterface(new OpsInterface("IF-PLC", "设备安全状态只读回读链路", "状态回读", IF_NORMAL, 31, 99.99, now, "设备状态只读回读通道正常"));
        putInterface(new OpsInterface("IF-VIDEO", "视频流接入", "视频服务", IF_NORMAL, 120, 99.60, now, "视频流稳定"));
        putInterface(new OpsInterface("IF-AUTH", "权限服务", "基础服务", IF_NORMAL, 25, 100.0, now, "鉴权服务正常"));
    }

    private void addDevices(String prefix, String typeName, String category, int count,
                            String[] nodes, String[] areas, OffsetDateTime now) {
        for (int i = 1; i <= count; i++) {
            int idx = (i - 1) % nodes.length;
            String id = prefix + "-" + String.format("%02d", i);
            int latency = 20 + (i * 7) % 60;
            int health = 92 + (i * 3) % 8;
            String name = typeName + " " + i;
            String area = areas[idx];
            String edgeNodeId = nodes[idx];
            // CAM-01 ~ CAM-08 与 AI 摄像头是同一批物理设备：身份/名称/区域以设备主数据为准，避免双源冲突。
            if ("CAM".equals(prefix) && i <= 8) {
                DemoDeviceMasterData.DeviceIdentity identity = deviceMasterData.device(id).orElse(null);
                if (identity != null) {
                    name = identity.name();
                    area = identity.areaName();
                }
            }
            OpsDevice d = new OpsDevice(id, name, typeName, category,
                    area, edgeNodeId, ONLINE, now, latency, health, null);
            devices.put(id, d);
        }
    }

    private void putInterface(OpsInterface itf) {
        interfaces.put(itf.id(), itf);
    }

    // ==================== 辅助映射 ====================

    private static boolean isScopeDeniedOrEmpty(UserContext ctx) {
        if (ctx == null) {
            return false;
        }
        if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
            return true;
        }
        return !ctx.global() && (ctx.activeScope() == null || ctx.activeScope().isEmpty());
    }

    private String resolveAreaName(String areaCode) {
        if (isBlank(areaCode)) {
            return "";
        }
        String trimmed = areaCode.trim();
        if (masterData != null) {
            return masterData.areas().stream()
                    .filter(a -> trimmed.equalsIgnoreCase(a.code()) || trimmed.equals(a.name()))
                    .map(DemoMasterData.DemoArea::name)
                    .findFirst()
                    .orElse(trimmed);
        }
        return trimmed;
    }

    private static String mapEdgeNodeStatus(DemoEdgeNode node) {
        if (!node.cloudConnected || EdgeNodeStatuses.OFFLINE.equalsIgnoreCase(node.status)) {
            return OFFLINE;
        }
        if (EdgeNodeStatuses.ERROR.equalsIgnoreCase(node.status)) {
            return FAULT;
        }
        if (EdgeNodeStatuses.DEGRADED.equalsIgnoreCase(node.status)
                || EdgeNodeStatuses.RECOVERING.equalsIgnoreCase(node.status)
                || node.clockDrift()
                || node.ruleMismatch()) {
            return DEGRADED;
        }
        return ONLINE;
    }

    private static String buildEdgeNodeIssue(DemoEdgeNode node, String status) {
        if (ONLINE.equals(status)) {
            return null;
        }
        if (!node.cloudConnected || OFFLINE.equals(status)) {
            return "云边连接中断，节点离线/自治运行";
        }
        if (!isBlank(node.lastError)) {
            return clip(node.lastError, 120);
        }
        if (node.clockDrift()) {
            return "节点时钟偏差 " + node.clockOffsetMs + "ms";
        }
        if (node.ruleMismatch()) {
            return "规则版本待同步（" + safeText(node.activeRuleVersion) + " / " + safeText(node.expectedRuleVersion) + "）";
        }
        return "边缘采集节点运行降级";
    }

    private static String mapDbCameraHealth(String healthCode) {
        if (isBlank(healthCode)) {
            return ONLINE;
        }
        return switch (healthCode.trim().toUpperCase(Locale.ROOT)) {
            case "NORMAL", "ONLINE", "OK" -> ONLINE;
            case "DEGRADED", "WARN", "WARNING" -> DEGRADED;
            case "FAULT", "ERROR" -> FAULT;
            case "OFFLINE", "DISCONNECTED" -> OFFLINE;
            default -> DEGRADED;
        };
    }

    private static String mapCameraInfoStatus(CameraInfo cam) {
        if (!cam.online()) {
            return OFFLINE;
        }
        String st = safeText(cam.state());
        if (st.contains("故障") || st.contains("异常")) {
            return FAULT;
        }
        if (st.contains("离线")) {
            return OFFLINE;
        }
        if (st.contains("降级") || cam.quality() < 0.7) {
            return DEGRADED;
        }
        return ONLINE;
    }

    private static String buildCameraInfoIssue(CameraInfo cam, String status) {
        if (ONLINE.equals(status)) {
            return null;
        }
        String st = safeText(cam.state());
        return st.isEmpty() ? "摄像头状态异常（只读监视）" : st;
    }

    private static String mapCollisionDeviceStatus(DemoCollisionDevice dev) {
        String health = safeText(dev.healthCode).toUpperCase(Locale.ROOT);
        String comm = safeText(dev.communication);
        String radar = safeText(dev.radarStatus);
        String st = safeText(dev.status);
        if (SensorHealth.RADAR_DOWN.equals(health)
                || radar.contains("故障") || radar.contains("异常")
                || comm.contains("故障")) {
            return FAULT;
        }
        if (comm.contains("离线") || comm.contains("中断") || st.contains("离线")
                || "OFFLINE".equalsIgnoreCase(st) || "OFFLINE".equalsIgnoreCase(comm)) {
            return OFFLINE;
        }
        if (SensorHealth.UNCERTAIN.equals(health) || comm.contains("降级") || radar.contains("待确认")) {
            return DEGRADED;
        }
        return ONLINE;
    }

    private static String buildCollisionDeviceIssue(DemoCollisionDevice dev, String status) {
        if (ONLINE.equals(status)) {
            return null;
        }
        if (FAULT.equals(status)) {
            return "防碰撞感知雷达或通信状态异常（只读监视）";
        }
        if (OFFLINE.equals(status)) {
            return "设备遥测通信离线（只读监视）";
        }
        return "感知测距健康态待确认（只读监视）";
    }

    private static int healthScoreFor(String status) {
        return switch (status) {
            case ONLINE -> 98;
            case DEGRADED -> 72;
            case FAULT -> 35;
            default -> 0;
        };
    }

    /** 成功次数占比（%），还没有任何记录时返回 null。 */
    private static Double successRate(long ok, long total) {
        if (total <= 0) {
            return null;
        }
        return Math.round((ok * 10000.0) / total) / 100.0;
    }

    private static OffsetDateTime parseOffsetDateTime(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static OffsetDateTime toZone(Instant at) {
        return at == null ? null : at.atZone(ZONE).toOffsetDateTime();
    }

    private static OffsetDateTime parseInstantToZone(String raw) {
        OffsetDateTime parsed = parseOffsetDateTime(raw);
        return parsed == null ? null : toZone(parsed.toInstant());
    }

    private static String safeText(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
