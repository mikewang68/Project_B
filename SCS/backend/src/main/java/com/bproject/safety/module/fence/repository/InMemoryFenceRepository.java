package com.bproject.safety.module.fence.repository;

import com.bproject.safety.module.fence.model.DemoFence;
import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.module.fence.model.FenceStatuses;
import com.bproject.safety.support.demo.DemoResettableStore;
import com.bproject.safety.support.siteplan.SitePlan;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/**
 * 内存围栏台账：坐标包 CAD-ZSB-V1.1 里的 4 个围栏。编号、名称、轮廓和缓冲距离取自
 * {@link com.bproject.safety.support.siteplan.SitePlan}，与 DTS 三维场景是同一批顶点。
 *
 * <p>Phase B：copy-on-read / copy-on-write——find/save 均经过 {@link DemoFence#copy()}，
 * 修改 find 返回的对象（含 polygon / nodes）但不调用 save 不会影响仓储内部状态。</p>
 */
@Repository
@Profile("!server")
public class InMemoryFenceRepository implements FenceRepository, DemoResettableStore {

    /** 每个围栏在台账里的责任班组和审批人。 */
    private static final Map<String, String[]> FENCE_OWNERS = Map.of(
            "FENCE-REBAR-HANDOVER", new String[]{"装卸一班、设备维保班", "安全主管 王海"},
            "FENCE-TIPPER-ZONE", new String[]{"设备维保班", "安全主管 王海"},
            "FENCE-SILO-LOADING", new String[]{"装卸二班", "安全主管 王海"},
            "FENCE-EAST-GATE", new String[]{"装卸一班、装卸二班", "安全主管 王海"});

    /** 演示种子默认的设备区域关联设备：2# 翻箱工位绑定 TIP-02，钢材门吊跨区绑定 CRANE-01；其余设备区走空间兜底。 */
    private static final Map<String, List<String>> DEFAULT_LINKED_DEVICES = Map.of(
            "FENCE-TIPPER-02", List.of("TIP-02"),
            "FENCE-REBAR-CRANE-ZONE", List.of("CRANE-01"));

    private final ConcurrentHashMap<String, DemoFence> store = new ConcurrentHashMap<>();
    /** 复查-D1：TO_REVIEW 草稿仓（id → 草稿全量对象）；生效版本保持在 store 不动。 */
    private final ConcurrentHashMap<String, DemoFence> draftStore = new ConcurrentHashMap<>();

    public InMemoryFenceRepository() {
        // 不在构造器隐式灌种；由 DemoSeedInitializer 在 app.demo.seed-enabled=true 时统一初始化。
    }

    /** 重新灌入种子（DemoResettableStore，仅 Demo 种子初始化器 / 测试调用）。 */
    @Override
    public void resetDemoData() {
        store.clear();
        draftStore.clear();
        seed().forEach(f -> store.put(f.id, f.copy()));
    }

    private List<DemoFence> seed() {
        OffsetDateTime now = OffsetDateTime.now();
        String version = SitePlan.VERSION.replace("CAD-ZSB-V", "v");
        java.util.List<DemoFence> list = new java.util.ArrayList<>();
        // 1. 坐标包 CAD-ZSB-V1.1 里的 4 条核心围栏（与 DTS/联锁坐标包顶点完全一致）
        for (SitePlan.Fence fence : SitePlan.get().fences()) {
            String[] owner = Objects.requireNonNull(FENCE_OWNERS.get(fence.id()), "缺少围栏的责任班组：" + fence.id());
            list.add(fence(fence.id(), fence.name(), fence.kind(), fence.tone(), fence.area(), fence.riskLevel(),
                    version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                    owner[0], owner[1], fence.polygon(), fence.bufferDistanceM(), now));
        }
        // 2. 全厂其余重点作业/电气高危/设备运行/股道侵限围栏（顶点与镂空内环均直接取自 给大连大.dwg CAD-ZSB-V1.1）
        list.add(fence("FENCE-REBAR-CRANE-ZONE", "钢材铁路门吊作业跨区围栏", "设备区域", "normal", "龙门吊作业区", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、设备维保班", "安全主管 王海",
                points(15.914, 54.037, 58.244, 54.037, 58.244, 61.180, 15.914, 61.180), 4.0, now));
        list.add(fence("FENCE-SUB-35KV", "35/10kV 变电所高压禁入围栏", "危险区域", "danger", "临时施工区域", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "电气运维班", "安全主管 王海",
                points(4.350, 79.236, 8.109, 79.236, 8.109, 87.569, 4.350, 87.569), 5.0, now));
        list.add(fence("FENCE-CRANE-SUB", "门吊变电所高压禁入围栏", "危险区域", "danger", "临时施工区域", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "电气运维班", "安全主管 王海",
                points(14.783, 50.329, 16.084, 50.329, 16.084, 51.662, 14.783, 51.662), 4.0, now));
        list.add(fence("FENCE-BOX-SUB-01", "1# 箱变高压禁入围栏", "危险区域", "danger", "临时施工区域", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "电气运维班", "安全主管 王海",
                points(25.673, 35.964, 26.286, 35.964, 26.286, 37.014, 25.673, 37.014), 2.0, now));
        list.add(fence("FENCE-BOX-SUB-02", "2# 箱变高压禁入围栏", "危险区域", "danger", "临时施工区域", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "电气运维班", "安全主管 王海",
                points(39.183, 35.881, 39.796, 35.881, 39.796, 36.931, 39.183, 36.931), 2.0, now));
        list.add(fence("FENCE-BOX-SUB-03", "3# 箱变高压禁入围栏", "危险区域", "danger", "车辆通道", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "电气运维班", "安全主管 王海",
                points(88.574, 68.210, 89.186, 68.210, 89.186, 69.260, 88.574, 69.260), 2.0, now));
        list.add(fence("FENCE-RAIL-SCALE", "100t 铁路轨道衡防闯入围栏", "预警区域", "warning", "临时施工区域", "预警",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、装卸二班", "安全主管 王海",
                points(2.932, 74.667, 4.586, 74.667, 4.586, 75.810, 2.932, 75.810), 4.0, now));
        list.add(fence("FENCE-MAINT-SHOP", "维修间临时检修清场围栏", "临时围栏", "temporary", "临时施工区域", "一般",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "设备维保班", "安全主管 王海",
                points(12.405, 44.271, 13.789, 44.271, 13.789, 47.226, 12.405, 47.226), 2.0, now));
        list.add(fence("FENCE-REBAR-BAY-07", "钢筋库 07 跨桥吊动态作业围栏", "设备区域", "normal", "装卸区 A", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班", "安全主管 王海",
                points(32.834, 37.036, 35.097, 37.036, 35.097, 51.467, 32.834, 51.467), 2.0, now));

        List<FencePoint> tip1Poly = points(35.954, 87.857, 36.984, 87.857, 36.984, 87.179, 38.116, 87.179,
                38.116, 85.821, 36.984, 85.821, 36.984, 85.143, 35.954, 85.143);
        List<FencePoint> tip2Poly = points(41.217, 87.857, 42.247, 87.857, 42.247, 87.179, 43.379, 87.179,
                43.379, 85.821, 42.247, 85.821, 42.247, 85.143, 41.217, 85.143);
        List<FencePoint> tip3Poly = points(47.533, 87.857, 48.563, 87.857, 48.563, 87.179, 49.695, 87.179,
                49.695, 85.821, 48.563, 85.821, 48.563, 85.143, 47.533, 85.143);
        List<FencePoint> tip4Poly = points(52.796, 87.857, 53.826, 87.857, 53.826, 87.179, 54.958, 87.179,
                54.958, 85.821, 53.826, 85.821, 53.826, 85.143, 52.796, 85.143);

        list.add(fence("FENCE-TIPPER-02", "2# 移动翻箱卸料协同电子围栏", "设备区域", "warning", "翻箱机区", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "设备维保班", "安全主管 王海", tip2Poly, 10.0, now));
        list.add(fence("FENCE-TIPPER-03", "3# 移动翻箱卸料协同电子围栏", "设备区域", "normal", "翻箱机区", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "设备维保班", "安全主管 王海", tip3Poly, 10.0, now));
        list.add(fence("FENCE-TIPPER-04", "4# 移动翻箱卸料协同电子围栏", "设备区域", "normal", "翻箱机区", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "设备维保班", "安全主管 王海", tip4Poly, 10.0, now));
        list.add(withHoles(fence("FENCE-BULK-CRANE-ZONE", "散料铁路门吊作业跨区围栏", "设备区域", "normal", "翻箱机区", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸二班、设备维保班", "安全主管 王海",
                points(13.085, 84.216, 69.777, 84.216, 69.777, 91.359, 13.085, 91.359), 4.0, now),
                List.of(tip1Poly, tip2Poly, tip3Poly, tip4Poly)));
        list.add(fence("FENCE-FLY-ASH-SILO", "粉煤灰筒仓库底定量散装安全围栏", "设备区域", "normal", "装卸区 B", "一般",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸二班", "安全主管 王海",
                points(38.274, 81.655, 55.116, 81.655, 55.116, 74.988, 38.274, 74.988), 8.0, now));
        list.add(withHoles(fence("FENCE-TIRE-CRANE", "轮胎式起重机作业区安全围栏", "设备区域", "normal", "车辆通道", "严重",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、装卸二班", "安全主管 王海",
                points(70.153, 69.021, 75.262, 69.021, 75.259, 88.621, 70.153, 88.621), 6.0, now),
                List.of(points(73.721, 84.252, 74.736, 84.252, 74.736, 85.610, 73.721, 85.610))));
        list.add(fence("FENCE-REBAR-PROC", "钢筋加工区作业预警围栏", "预警区域", "warning", "临时施工区域", "预警",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班", "安全主管 王海",
                points(24.306, 11.900, 22.465, 18.443, 37.555, 18.443, 34.428, 11.900), 6.0, now));
        list.add(withHoles(fence("FENCE-OPEN-STORAGE", "露天堆放区交叉作业预警围栏", "预警区域", "warning", "临时施工区域", "预警",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、设备维保班", "安全主管 王海",
                points(10.275, 54.181, 10.936, 58.029, 13.921, 57.964, 13.921, 43.157, 12.820, 43.157, 9.392, 48.926), 6.0, now),
                List.of(points(13.789, 47.226, 12.405, 47.226, 12.405, 44.271, 13.789, 44.271))));
        // 3. 4 条铁路股道侵限带（按遗留清单 L-02 先取 ±2.0m 默认侵限宽度，待现场标定核实）
        list.add(fence("FENCE-TRACK-H1", "货1股道侵限带（待现场核定）", "危险区域", "danger", "翻箱机区", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸二班、设备维保班", "安全主管 王海",
                points(13.085, 90.049, 69.777, 90.049, 69.777, 91.001, 13.085, 91.001), 0.0, now));
        list.add(fence("FENCE-TRACK-H2", "货2股道侵限带（待现场核定）", "危险区域", "danger", "翻箱机区", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸二班、设备维保班", "安全主管 王海",
                points(13.085, 88.859, 69.777, 88.859, 69.777, 89.811, 13.085, 89.811), 0.0, now));
        list.add(fence("FENCE-TRACK-H3", "货3股道侵限带（待现场核定）", "危险区域", "danger", "龙门吊作业区", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、设备维保班", "安全主管 王海",
                points(15.914, 59.870, 58.244, 59.870, 58.244, 60.822, 15.914, 60.822), 0.0, now));
        list.add(fence("FENCE-TRACK-H4", "货4股道侵限带（待现场核定）", "危险区域", "danger", "龙门吊作业区", "紧急",
                version, FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                "装卸一班、设备维保班", "安全主管 王海",
                points(15.914, 58.680, 58.244, 58.680, 58.244, 59.632, 15.914, 59.632), 0.0, now));
        return list;
    }

    private static DemoFence withHoles(DemoFence fence, List<List<FencePoint>> holes) {
        fence.holes = holes;
        return fence;
    }

    private static List<FencePoint> points(double... coords) {
        java.util.List<FencePoint> pts = new java.util.ArrayList<>(coords.length / 2);
        for (int i = 0; i + 1 < coords.length; i += 2) {
            pts.add(new FencePoint(coords[i], coords[i + 1]));
        }
        return pts;
    }

    private DemoFence fence(String id, String name, String kind, String tone, String area, String risk,
                            String version, String status, String start, String end, String teams,
                            String approver, List<FencePoint> polygon, double bufferDistance, OffsetDateTime now) {
        DemoFence f = new DemoFence();
        f.id = id;
        f.name = name;
        f.kind = kind;
        f.tone = tone;
        f.area = area;
        // 种子中文风险仅用于装配，落模型统一转机器 code；status 已为 FenceStatuses code。
        f.riskCode = com.bproject.safety.module.alert.model.RiskLevels.normalize(risk);
        f.version = version;
        f.statusCode = status;
        f.effectiveAt = start;
        f.expiresAt = end;
        f.teams = teams;
        f.approver = approver;
        f.polygon = new java.util.ArrayList<>(polygon);
        f.linkedDeviceIds = new java.util.ArrayList<>(DEFAULT_LINKED_DEVICES.getOrDefault(id, List.of()));
        f.bufferDistance = bufferDistance;
        f.bufferPolygon = com.bproject.safety.common.geo.Polygon2D.expandPolygon(f.polygon, f.bufferDistance);
        f.edgeTotal = 4;
        boolean effective = FenceStatuses.EFFECTIVE.equals(status);
        f.nodes = effective ? DemoFence.successNodes() : DemoFence.pendingNodes();
        f.edgeSynced = effective ? 4 : 0;
        f.createdAt = now;
        f.updatedAt = now;
        return f;
    }

    @Override
    public List<DemoFence> findAll() {
        return store.values().stream()
                .filter(f -> !f.isDeleted)
                .map(DemoFence::copy)
                .sorted(Comparator.comparing(f -> f.id)).toList();
    }

    @Override
    public Optional<DemoFence> findById(String id) {
        DemoFence f = store.get(id);
        return (f == null || f.isDeleted) ? Optional.empty() : Optional.of(f.copy());
    }

    @Override
    public DemoFence save(DemoFence fence) {
        DemoFence incoming = fence.copy();
        if (incoming.scope() == null) {
            var ctx = com.bproject.safety.config.ScsCentralScope.current();
            if (ctx != null && !ctx.global()
                    && ctx.scopeMode() == com.bproject.iam.context.ScopeSql.Mode.SCOPED
                    && ctx.activeScope() != null && ctx.activeScope().size() == 1) {
                var tuple = ctx.activeScope().get(0);
                incoming.projectId = tuple.projectId();
                incoming.regionId = tuple.regionId();
                incoming.subsystemCode = tuple.subsystemCode();
            }
        }
        // 复查-D1：已生效/版本异常围栏编辑进入 TO_REVIEW 时，生效版本保持运行，
        // 新几何进草稿仓；发布（EFFECTIVE）时整体替换并清草稿（指针切换语义）
        DemoFence current = store.get(incoming.id);
        if (current != null
                && ("EFFECTIVE".equals(current.statusCode) || "MISMATCH".equals(current.statusCode))
                && "TO_REVIEW".equals(incoming.statusCode)) {
            DemoFence governing = current.copy();
            governing.statusCode = incoming.statusCode;
            governing.approver = incoming.approver;
            governing.updatedAt = incoming.updatedAt;
            store.put(governing.id, governing);
            draftStore.put(incoming.id, incoming.copy());
            return governing.copy();
        }
        if ("EFFECTIVE".equals(incoming.statusCode)) {
            draftStore.remove(incoming.id);
        }
        store.put(incoming.id, incoming.copy());
        return incoming.copy();
    }

    @Override
    public java.util.Optional<DemoFence> findDraft(String id) {
        DemoFence draft = id == null ? null : draftStore.get(id);
        return draft == null ? java.util.Optional.empty() : java.util.Optional.of(draft.copy());
    }

    private DemoFence legacySave(DemoFence fence) {
        DemoFence persisted = fence.copy();
        store.put(fence.id, persisted);
        return persisted.copy();
    }

    @Override
    public long count() {
        return store.values().stream().filter(f -> !f.isDeleted).count();
    }
}
