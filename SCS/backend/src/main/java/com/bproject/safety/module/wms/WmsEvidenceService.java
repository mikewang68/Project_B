package com.bproject.safety.module.wms;

import com.bproject.safety.module.wms.WmsDtos.HttpReadOutcome;
import com.bproject.safety.module.wms.WmsDtos.SiloQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.SteelQueryRequest;
import com.bproject.safety.module.wms.WmsDtos.WmsClientStatusView;
import com.bproject.safety.module.wms.WmsDtos.WmsEvidenceVerdict;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import org.springframework.stereotype.Service;

/**
 * 第四阶段（R4）WMS 只读证据查询与判定记录服务。
 *
 * <p>严格遵守 ★1.3.1 / ★9.3.2 安全边界：仅发起只读 GET 查询并留存脱敏对账判定记录，
 * 绝不创建或续期锁、绝不签发真实许可、绝不发回调、绝不下发任何设备控制动作。</p>
 */
@Service
public class WmsEvidenceService {

    private final WmsIntegrationProperties props;
    private final WmsReadOnlyClient client;
    private final WmsEvidenceEvaluator evaluator;
    private final Deque<WmsEvidenceVerdict> verdicts = new ConcurrentLinkedDeque<>();

    public WmsEvidenceService(WmsIntegrationProperties props,
                              WmsReadOnlyClient client,
                              WmsEvidenceEvaluator evaluator) {
        this.props = props;
        this.client = client;
        this.evaluator = evaluator;
    }

    public WmsClientStatusView status() {
        String issue = client.configurationIssue();
        int stationVerdictCount = (int) verdicts.stream()
                .filter(this::belongsToConfiguredStation)
                .count();
        return new WmsClientStatusView(
                props.isEnabled(),
                issue.isEmpty(),
                issue.isEmpty() ? null : issue,
                props.getProjectId(),
                props.getRegionId(),
                props.getSiteId(),
                client.sanitizedBaseOrigin(),
                props.getJwtIssuer(),
                props.getJwtSubject(),
                props.getJwtAudience(),
                props.getJwtScope(),
                props.getJwtTtlSeconds(),
                props.getTimeoutMs(),
                props.getMaxResponseBytes(),
                props.getSteelMaxAgeMs(),
                props.getLevelMaxAgeMs(),
                props.getWeightMaxAgeMs(),
                props.getReweighToleranceKg(),
                true,
                stationVerdictCount);
    }

    public WmsEvidenceVerdict checkSteelLocation(SteelQueryRequest request) {
        HttpReadOutcome outcome = client.fetchSteelLocationStatus(request);
        WmsEvidenceVerdict verdict = evaluator.evaluateSteel(request, outcome);
        record(verdict);
        return verdict;
    }

    public WmsEvidenceVerdict checkSiloMetering(SiloQueryRequest request) {
        HttpReadOutcome outcome = client.fetchSiloMetering(request);
        WmsEvidenceVerdict verdict = evaluator.evaluateSilo(request, outcome);
        record(verdict);
        return verdict;
    }

    public List<WmsEvidenceVerdict> recentVerdicts(int limit, String taskIdFilter) {
        int capped = Math.max(1, Math.min(limit, 200));
        String cleanTask = (taskIdFilter == null || taskIdFilter.isBlank()) ? null : taskIdFilter.trim();
        List<WmsEvidenceVerdict> result = new ArrayList<>();
        for (WmsEvidenceVerdict v : verdicts) {
            if (!belongsToConfiguredStation(v)) {
                continue;
            }
            if (cleanTask != null && !cleanTask.equals(v.taskId())) {
                continue;
            }
            result.add(v);
            if (result.size() >= capped) {
                break;
            }
        }
        return List.copyOf(result);
    }

    public void clearStateForTest() {
        verdicts.clear();
        evaluator.clearSpanHistory();
    }

    private void record(WmsEvidenceVerdict verdict) {
        if (verdict == null
                || "WMS_SCOPE_DENIED".equals(verdict.reasonCode())
                || !belongsToConfiguredStation(verdict)) {
            return;
        }
        verdicts.addFirst(verdict);
        int max = Math.max(10, Math.min(props.getMaxVerdictHistory(), 2000));
        while (verdicts.size() > max) {
            verdicts.pollLast();
        }
    }

    private boolean belongsToConfiguredStation(WmsEvidenceVerdict verdict) {
        if (verdict == null) {
            return false;
        }
        String configuredProject = props.getProjectId();
        String configuredSite = props.getSiteId();
        if (configuredProject == null || configuredProject.isBlank()
                || configuredSite == null || configuredSite.isBlank()) {
            return false;
        }
        return configuredProject.equals(verdict.projectId())
                && configuredSite.equals(verdict.siteId());
    }
}
