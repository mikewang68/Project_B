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
        return SitePlan.get().fences().stream()
                .map(fence -> {
                    String[] owner = Objects.requireNonNull(FENCE_OWNERS.get(fence.id()), "缺少围栏的责任班组：" + fence.id());
                    return fence(fence.id(), fence.name(), fence.kind(), fence.tone(), fence.area(), fence.riskLevel(),
                            SitePlan.VERSION.replace("CAD-ZSB-V", "v"), FenceStatuses.EFFECTIVE, "2026-12-13 08:00", "长期有效",
                            owner[0], owner[1], fence.polygon(), fence.bufferDistanceM(), now);
                })
                .toList();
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
        // 复查-D1：已生效/版本异常围栏编辑进入 TO_REVIEW 时，生效版本保持运行，
        // 新几何进草稿仓；发布（EFFECTIVE）时整体替换并清草稿（指针切换语义）
        DemoFence current = store.get(fence.id);
        if (current != null
                && ("EFFECTIVE".equals(current.statusCode) || "MISMATCH".equals(current.statusCode))
                && "TO_REVIEW".equals(fence.statusCode)) {
            DemoFence governing = current.copy();
            governing.statusCode = fence.statusCode;
            governing.approver = fence.approver;
            governing.updatedAt = fence.updatedAt;
            store.put(governing.id, governing);
            draftStore.put(fence.id, fence.copy());
            return governing.copy();
        }
        if ("EFFECTIVE".equals(fence.statusCode)) {
            draftStore.remove(fence.id);
        }
        store.put(fence.id, fence.copy());
        return fence.copy();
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
