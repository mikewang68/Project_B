package com.bproject.safety.module.psms;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.ActiveOrdersBoardSnapshot;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.BoardWorkOrder;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawActiveOrderRow;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawActiveOrdersEnvelope;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineEnvelope;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.RawTimelineRow;
import com.bproject.safety.module.psms.PsmsIntegrationDtos.WorkOrderTimelineView;
import com.bproject.safety.support.masterdata.DemoDeviceMasterData;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 工艺在制工单同步与安全看板投影服务（API_SCS_EX_ACTIVE_WO / API_SCS_EX_WO_TIMELINE）。
 *
 * <p>核心安全约束：
 * <ol>
 *   <li>按行 {@code version} 单调递增防旧状态覆盖新状态；乱序或回退快照不会覆盖更高版本行。</li>
 *   <li>空数组、断连、工单从在制列表消失均<strong>不得</strong>推断区域安全。</li>
 *   <li>设备或工位无法唯一匹配时明确标为“待核对（PENDING_VERIFICATION）”。</li>
 *   <li>{@code blocked=false} 仅表示工艺未挂起，不代表安全清场或放行。</li>
 *   <li>工单归档退出在制列表后，仍可按原 {@code taskId} 查询工序时间轴用于事件复盘。</li>
 * </ol>
 */
@Service
@ConditionalOnProperty(name = "app.psms-integration.enabled", havingValue = "true")
public class PsmsActiveOrderService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final PsmsProcessReadClient readClient;
    private final PsmsSiteCatalog catalog;
    private final DemoDeviceMasterData deviceMasterData;
    private final ObjectProvider<PsmsPermitLedgerService> permitLedgerProvider;
    private final Clock clock;

    /** 按 taskId 保留见过的最高版本记录，防止旧 version 覆盖新 version。 */
    private final Map<String, RawActiveOrderRow> latestByTaskId = new LinkedHashMap<>();
    /** 当前仍在制集合（每次成功同步按最新有效快照更新，归档工单退出该集合）。 */
    private final Set<String> currentActiveTaskIds = new LinkedHashSet<>();
    /** 曾经在制但后续退出在制列表的归档工单集合。 */
    private final Set<String> archivedTaskIds = new LinkedHashSet<>();
    private Long lastLedgerRevision;
    private String lastConnectionStatus = "NOT_SYNCED";
    private String lastConnectionNote = "尚未同步工艺在制工单";
    private String lastSyncedAt;
    private int staleVersionIgnoredCount;

    public PsmsActiveOrderService(PsmsProcessReadClient readClient,
                                  PsmsSiteCatalog catalog,
                                  DemoDeviceMasterData deviceMasterData,
                                  ObjectProvider<PsmsPermitLedgerService> permitLedgerProvider,
                                  Clock clock) {
        this.readClient = readClient;
        this.catalog = catalog;
        this.deviceMasterData = deviceMasterData;
        this.permitLedgerProvider = permitLedgerProvider;
        this.clock = clock;
    }

    /** 主动拉取 S1 在制工单并合并至安全看板视图。 */
    public synchronized ActiveOrdersBoardSnapshot syncAndSnapshot() {
        var result = readClient.fetchActiveOrders();
        String now = nowIso();
        lastSyncedAt = now;
        if ("FORBIDDEN".equals(result.status())) {
            lastConnectionStatus = "FORBIDDEN";
            lastConnectionNote = result.note();
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN, result.note());
        }
        if (!result.ok() || result.payload() == null) {
            lastConnectionStatus = result.status();
            lastConnectionNote = result.note();
            // 断连或上游异常时绝不清空或伪造“区域安全”，显式返回断连状态
            return buildSnapshot();
        }
        applyEnvelope(result.payload(), now);
        return buildSnapshot();
    }

    /** 返回当前内存态安全看板快照（不触发外部请求）。 */
    public synchronized ActiveOrdersBoardSnapshot currentSnapshot() {
        return buildSnapshot();
    }

    /** 查询指定工单的工艺工序时间轴（归档退出在制列表后仍可查询）。 */
    public WorkOrderTimelineView queryTimeline(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw ApiException.badRequest("查询工艺时间轴必须提供 taskId");
        }
        String cleanId = taskId.trim();
        var result = readClient.fetchTimeline(cleanId);
        if ("FORBIDDEN".equals(result.status())) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN, result.note());
        }
        boolean archived;
        synchronized (this) {
            archived = archivedTaskIds.contains(cleanId) && !currentActiveTaskIds.contains(cleanId);
        }
        if (!result.ok() || result.payload() == null) {
            return new WorkOrderTimelineView(
                    cleanId,
                    result.status(),
                    result.note(),
                    null,
                    nowIso(),
                    archived,
                    List.of());
        }
        RawTimelineEnvelope env = result.payload();
        List<RawTimelineRow> sorted = env.data().stream()
                .sorted(Comparator
                        .comparing((RawTimelineRow r) -> r.version() == null ? Integer.MAX_VALUE : r.version())
                        .thenComparing(r -> r.occurredAt() == null ? "" : r.occurredAt())
                        .thenComparing(r -> r.receivedAt() == null ? "" : r.receivedAt()))
                .toList();
        return new WorkOrderTimelineView(
                cleanId,
                "CONNECTED",
                "已获取工艺工序时间轴",
                env.revision(),
                nowIso(),
                archived,
                sorted);
    }

    /** 查找当前与指定设备关联的在制工单号（供告警复盘上下文自动关联）。 */
    public synchronized Optional<String> findActiveTaskIdByDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return Optional.empty();
        }
        String target = deviceId.trim();
        for (String taskId : currentActiveTaskIds) {
            RawActiveOrderRow row = latestByTaskId.get(taskId);
            if (row != null && row.device() != null && row.device().equalsIgnoreCase(target)) {
                return Optional.of(taskId);
            }
        }
        return Optional.empty();
    }

    /** 仅供隔离测试重置内存状态。 */
    synchronized void resetForTest() {
        latestByTaskId.clear();
        currentActiveTaskIds.clear();
        archivedTaskIds.clear();
        lastLedgerRevision = null;
        lastConnectionStatus = "NOT_SYNCED";
        lastConnectionNote = "尚未同步工艺在制工单";
        lastSyncedAt = null;
        staleVersionIgnoredCount = 0;
    }

    synchronized void applyEnvelope(RawActiveOrdersEnvelope env, String syncedAt) {
        lastConnectionStatus = "CONNECTED";
        lastSyncedAt = syncedAt;
        boolean snapshotStale = env.revision() != null && lastLedgerRevision != null
                && env.revision() < lastLedgerRevision;
        if (snapshotStale) {
            staleVersionIgnoredCount++;
            lastConnectionNote = "收到滞后台账版本 revision=" + env.revision()
                    + "（当前=" + lastLedgerRevision + "），已保留最新在制状态，未回退";
            return;
        }
        if (env.revision() != null) {
            lastLedgerRevision = env.revision();
        }

        Set<String> seenInSnapshot = new LinkedHashSet<>();
        for (RawActiveOrderRow incoming : env.data()) {
            String taskId = incoming.taskId();
            seenInSnapshot.add(taskId);
            RawActiveOrderRow existing = latestByTaskId.get(taskId);
            int incomingVer = incoming.version() == null ? 0 : incoming.version();
            int existingVer = existing == null || existing.version() == null ? -1 : existing.version();
            if (existing != null && incomingVer < existingVer) {
                staleVersionIgnoredCount++;
                continue;
            }
            latestByTaskId.put(taskId, incoming);
            archivedTaskIds.remove(taskId);
        }

        // 上一轮在制但本次已消失的工单视为归档/退出在制列表，但不推断区域安全
        for (String prevTaskId : new ArrayList<>(currentActiveTaskIds)) {
            if (!seenInSnapshot.contains(prevTaskId)) {
                currentActiveTaskIds.remove(prevTaskId);
                archivedTaskIds.add(prevTaskId);
            }
        }
        currentActiveTaskIds.addAll(seenInSnapshot);

        if (currentActiveTaskIds.isEmpty()) {
            lastConnectionNote = "工艺在制工单为空（空列表不代表区域安全，仍须独立安全核验）";
        } else {
            lastConnectionNote = "已同步 " + currentActiveTaskIds.size() + " 笔工艺在制工单";
        }
    }

    private ActiveOrdersBoardSnapshot buildSnapshot() {
        PsmsPermitLedgerService ledger = permitLedgerProvider.getIfAvailable();
        List<BoardWorkOrder> boardRows = new ArrayList<>();
        for (String taskId : currentActiveTaskIds) {
            RawActiveOrderRow row = latestByTaskId.get(taskId);
            if (row == null) {
                continue;
            }
            boardRows.add(toBoardOrder(row, ledger));
        }
        return new ActiveOrdersBoardSnapshot(
                lastConnectionStatus,
                lastConnectionNote,
                lastLedgerRevision,
                lastSyncedAt,
                staleVersionIgnoredCount,
                false,
                List.copyOf(boardRows),
                List.copyOf(archivedTaskIds));
    }

    private BoardWorkOrder toBoardOrder(RawActiveOrderRow row, PsmsPermitLedgerService ledger) {
        List<String> notes = new ArrayList<>();
        var byWorkPos = catalog.findUniqueByWorkPosition(row.workPosition());
        var byDevice = catalog.findUniqueByDevice(row.device());
        boolean deviceKnownInMaster = row.device() != null && deviceMasterData.device(row.device()).isPresent();

        PsmsSiteCatalog.AreaMapping matched = null;
        if (byWorkPos.isPresent() && byDevice.isPresent()) {
            if (byWorkPos.get().canonicalAreaCode().equals(byDevice.get().canonicalAreaCode())) {
                matched = byWorkPos.get();
            } else {
                notes.add("工位 " + row.workPosition() + "（" + byWorkPos.get().canonicalAreaCode()
                        + "）与设备 " + row.device() + "（" + byDevice.get().canonicalAreaCode() + "）所属区域冲突，待核对");
            }
        } else if (byWorkPos.isPresent()) {
            if (row.device() == null || catalog.supportsDevice(byWorkPos.get(), row.device())) {
                matched = byWorkPos.get();
            } else {
                notes.add("设备 " + row.device() + " 未在工位 " + row.workPosition()
                        + " 对应区域内唯一匹配" + (deviceKnownInMaster ? "（跨区设备）" : "（未登记设备）") + "，待核对");
            }
        } else if (byDevice.isPresent()) {
            if (row.workPosition() == null) {
                notes.add("缺少工位编码 workPosition，无法唯一确定作业工位，待核对");
            } else {
                notes.add("工位 " + row.workPosition() + " 未在 SCS 映射表中唯一匹配，待核对");
            }
        } else {
            if (row.workPosition() == null || row.workPosition().isBlank()) {
                notes.add("缺少工位编码 workPosition，待核对");
            } else {
                notes.add("工位 " + row.workPosition() + " 无法唯一匹配 SCS 区域，待核对");
            }
            if (row.device() == null || row.device().isBlank()) {
                notes.add("缺少设备编码 device，待核对");
            } else {
                notes.add("设备 " + row.device() + " 无法唯一匹配 SCS 设备台账，待核对");
            }
        }

        String matchStatus = matched != null ? "MATCHED" : "PENDING_VERIFICATION";
        String matchLabel = matched != null ? "已匹配" : "待核对";

        String permitId = null;
        String permitStatus = null;
        if (ledger != null) {
            var latestPermit = ledger.findLatestPermitForTask(row.taskId());
            if (latestPermit.isPresent()) {
                permitId = latestPermit.get().permitId();
                permitStatus = latestPermit.get().permitStatus();
            }
        }

        return new BoardWorkOrder(
                row.taskId(),
                row.version() == null ? 0 : row.version(),
                row.cargo(),
                row.spec(),
                row.stage(),
                row.step(),
                row.node(),
                row.device(),
                row.workPosition(),
                row.storage(),
                Boolean.TRUE.equals(row.blocked()),
                row.updatedAt(),
                matched == null ? null : matched.canonicalAreaCode(),
                matched == null ? null : matched.areaName(),
                matched == null ? List.of() : matched.fenceIds(),
                matchStatus,
                matchLabel,
                List.copyOf(notes),
                permitId,
                permitStatus,
                false);
    }

    private String nowIso() {
        return OffsetDateTime.now(clock.withZone(SHANGHAI)).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
