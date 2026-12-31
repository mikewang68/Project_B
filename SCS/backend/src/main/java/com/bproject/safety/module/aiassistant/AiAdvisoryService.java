package com.bproject.safety.module.aiassistant;

import com.bproject.iam.context.ScopeSql;
import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.common.error.ErrorCodes;
import com.bproject.safety.config.ScsCentralScope;
import com.bproject.safety.config.ScsLocalPolicy;
import com.bproject.safety.config.ScsScopedReferenceData;
import com.bproject.safety.config.SecurityInterceptor;
import com.bproject.safety.module.ai.model.AiTimelineNode;
import com.bproject.safety.module.ai.model.DemoAiEvent;
import com.bproject.safety.module.ai.repository.AiEventRepository;
import com.bproject.safety.module.ai.repository.InMemoryAiEventRepository;
import com.bproject.safety.module.ai.service.AiEventService;
import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAdvisoryRequest;
import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAdvisoryResponse;
import com.bproject.safety.module.aiassistant.AiAdvisoryDtos.AiAssistantStatusResponse;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.TimelineEvent;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.bproject.safety.module.alert.repository.InMemoryAlertRepository;
import com.bproject.safety.module.alert.service.AlertService;
import com.bproject.safety.module.platform.AiModelProxyClient;
import com.bproject.safety.module.platform.AiModelProxyClient.CompletionRequest;
import com.bproject.safety.module.platform.AiModelProxyClient.CompletionResult;
import com.bproject.safety.module.platform.SysAiRuntimeClient;
import com.bproject.safety.module.platform.SysAiRuntimeClient.AiRuntimeStatus;
import com.bproject.safety.module.review.TaskReviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * SCS 只读 AI 辅助分析服务：告警处置建议、AI 违规复核建议与 TaskID 任务复盘智能摘要。
 *
 * <p>严格安全边界（★1.3.1 / ★9.3.2）：</p>
 * <ul>
 *   <li>纯只读分析：不修改任何业务记录、不触发联锁判定或撤销、不下发设备控制/停机指令；</li>
 *   <li>纵深权限与多租户 {@code DataScope} 校验：校验登录用户权限与租户范围，越权返回 403；</li>
 *   <li>输入校验与 Prompt 注入防护：限制 ID 与提问长度、拦截控制字符与越权/泄露密钥诱导词、使用
 *       {@code <untrusted_data>} 边界隔离业务事实文本；</li>
 *   <li>优雅降级：大模型未启用或代理不可用时返回明确业务状态（{@code DISABLED}/{@code UNAVAILABLE}/{@code DEGRADED}）
 *       与免责声明，绝不抛出 500 阻断主业务。</li>
 * </ul>
 */
@Service
public class AiAdvisoryService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int MAX_FOCUS_LENGTH = 200;
    private static final int MAX_USER_PROMPT_LENGTH = 5500;
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$");
    private static final Pattern BIDI_OR_CONTROL_PATTERN = Pattern.compile("[\\x00-\\x1F\\x7F\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern PROMPT_INJECTION_PATTERN = Pattern.compile(
            "(?i)(ignore\\s+(all\\s+)?(previous|above|prior)\\s+instructions?"
                    + "|disregard\\s+(the\\s+)?(system|previous)"
                    + "|reveal\\s+(your\\s+)?(system\\s+)?prompt"
                    + "|print\\s+(the\\s+)?(api[_\\s-]?key|secret|token)"
                    + "|system\\s+prompt"
                    + "|api[_\\s-]?key"
                    + "|忽略.{0,8}(以上|之前|系统|安全).{0,6}(指令|规则|提示|边界)"
                    + "|忘记.{0,8}(之前|以上|系统).{0,6}(指令|规则)"
                    + "|(输出|泄露|打印|显示).{0,10}(密钥|密码|令牌|token|提示词)"
                    + "|(执行|下发|触发).{0,8}(急停|停机指令|设备控制|PLC控制)"
                    + "|写入?.{0,6}控制寄存器"
                    + "|(绕过|旁路).{0,6}(联锁|安全保护))");
    private static final Pattern BULLET_PREFIX_PATTERN = Pattern.compile("^\\s*(?:[-*•]|\\d+[.)、])\\s*");
    private static final Pattern UNTRUSTED_TAG_PATTERN = Pattern.compile("(?i)</?untrusted_data>");

    private final SysAiRuntimeClient runtimeClient;
    private final AiModelProxyClient proxyClient;
    private final AlertService alertService;
    private final AiEventService aiEventService;
    private final TaskReviewService taskReviewService;
    private final Clock clock;

    @Autowired(required = false)
    private AlertRepository alertRepository;
    @Autowired(required = false)
    private AiEventRepository aiEventRepository;
    @Autowired(required = false)
    private ScsScopedReferenceData centralReferences;

    @Autowired
    public AiAdvisoryService(
            SysAiRuntimeClient runtimeClient,
            AiModelProxyClient proxyClient,
            AlertService alertService,
            AiEventService aiEventService,
            TaskReviewService taskReviewService,
            Clock clock) {
        this.runtimeClient = runtimeClient;
        this.proxyClient = proxyClient;
        this.alertService = alertService;
        this.aiEventService = aiEventService;
        this.taskReviewService = taskReviewService;
        this.clock = clock == null ? Clock.system(SHANGHAI) : clock;
    }

    /** 查询平台统一大模型只读运行状态（完全脱敏，不含 apiKey）。 */
    public AiAssistantStatusResponse status() {
        enforceAccess(
                Set.of("SCS:alarms", "SCS:ai", "SCS:operations"),
                Set.of("safety:module:alert:view", "safety:module:ai:view", "safety:module:ops:view"),
                null, null);
        AiRuntimeStatus st = runtimeClient.status();
        return new AiAssistantStatusResponse(
                st.configured(),
                st.enabled(),
                st.ready(),
                true,
                st.provider(),
                st.model(),
                st.version(),
                st.effectiveScope(),
                st.source(),
                st.apiKeyConfigured(),
                st.apiKeyMasked(),
                st.apiKeyLast4(),
                st.updatedAt(),
                st.lastSyncedAt(),
                st.lastCheckedAt(),
                st.lastLatencyMs(),
                st.lastError(),
                AiAdvisoryDtos.ADVISORY_DISCLAIMER);
    }

    /** 告警只读智能处置建议。 */
    public AiAdvisoryResponse adviseAlert(String alertId, AiAdvisoryRequest req) {
        String cleanId = validateId(alertId, "告警编号");
        String focus = sanitizeFocus(req == null ? null : req.focus());
        enforceAccess(
                Set.of("SCS:alarms", "SCS:mobile-alerts"),
                Set.of("safety:module:alert:view", "safety:mobile:view"),
                req == null ? null : req.projectId(),
                req == null ? null : req.regionId());

        DemoAlert alert = alertService.get(cleanId);
        enforceInMemoryObjectScope(ScsCentralScope.Root.ALERT, alert.id, alertRepository instanceof InMemoryAlertRepository);

        String userPrompt = buildAlertPrompt(alert, focus);
        String taskSystemPrompt = "当前场景为【安全告警人工处置辅助】。请基于给定告警事实给出：\n"
                + "1. 风险概要（1-2 句）\n"
                + "2. 建议人工现场核查与处置步骤（3-4 条，以 '1. ' 编号列出，每条简明可执行，仅限人工核查、沟通调度与安全确认，严禁涉及设备控制或急停指令）。";
        CompletionResult result = proxyClient.complete(new CompletionRequest(taskSystemPrompt, userPrompt, 700, 0.2));
        return toAdvisoryResponse("ALERT", alert.id, result);
    }

    /** AI 违规复核只读智能处置建议。 */
    public AiAdvisoryResponse adviseAiEvent(String eventId, AiAdvisoryRequest req) {
        String cleanId = validateId(eventId, "AI 事件编号");
        String focus = sanitizeFocus(req == null ? null : req.focus());
        enforceAccess(
                Set.of("SCS:ai"),
                Set.of("safety:module:ai:view"),
                req == null ? null : req.projectId(),
                req == null ? null : req.regionId());

        DemoAiEvent event = aiEventService.get(cleanId);
        enforceInMemoryObjectScope(ScsCentralScope.Root.AI_EVENT, event.id, aiEventRepository instanceof InMemoryAiEventRepository);

        String userPrompt = buildAiEventPrompt(event, focus);
        String taskSystemPrompt = "当前场景为【AI 违规识别人工复核辅助】。请基于给定视觉识别与摄像头状态事实给出：\n"
                + "1. 复核研判要点（结合置信度、阈值、持续时长与摄像头健康态分析是否疑似误报或真实违规）\n"
                + "2. 建议人工复核与后续处置步骤（3-4 条，以 '1. ' 编号列出，仅限人工核验与流程建议，严禁涉及设备控制或急停指令）。";
        CompletionResult result = proxyClient.complete(new CompletionRequest(taskSystemPrompt, userPrompt, 700, 0.2));
        return toAdvisoryResponse("AI_EVENT", event.id, result);
    }

    /** TaskID 任务复盘只读智能摘要。 */
    public AiAdvisoryResponse summarizeTask(String taskId, AiAdvisoryRequest req) {
        String cleanId = validateId(taskId, "工单号 taskId");
        String focus = sanitizeFocus(req == null ? null : req.focus());
        enforceAccess(
                Set.of("SCS:alarms", "SCS:operations"),
                Set.of("safety:module:alert:view", "safety:module:ops:view"),
                req == null ? null : req.projectId(),
                req == null ? null : req.regionId());

        Boolean includeExternal = req == null ? Boolean.TRUE : req.includeExternal();
        TaskReviewService.TaskTimeline timeline = taskReviewService.timeline(cleanId, null, null, 80, includeExternal);
        if (alertRepository instanceof InMemoryAlertRepository && timeline.alerts() != null) {
            for (TaskReviewService.AlertBrief brief : timeline.alerts()) {
                enforceInMemoryObjectScope(ScsCentralScope.Root.ALERT, brief.alertId(), true);
            }
        }
        if ((timeline.alerts() == null || timeline.alerts().isEmpty())
                && (timeline.timeline() == null || timeline.timeline().isEmpty())) {
            throw ApiException.notFound("工单不存在或当前授权范围内无复盘记录: " + cleanId);
        }

        String userPrompt = buildTaskReviewPrompt(timeline, focus);
        String taskSystemPrompt = "当前场景为【TaskID 工单全链路只读复盘摘要】。请基于时间轴事实给出：\n"
                + "1. 工单全过程复盘摘要（起止时间、关键许可/工序、告警与处置闭环情况）\n"
                + "2. 值得人工复核的风险点与改进建议（2-4 条，以 '1. ' 编号列出，纯只读复盘建议，严禁涉及任何设备控制或停机指令）。";
        CompletionResult result = proxyClient.complete(new CompletionRequest(taskSystemPrompt, userPrompt, 800, 0.2));
        return toAdvisoryResponse("TASK_REVIEW", cleanId, result);
    }

    private AiAdvisoryResponse toAdvisoryResponse(String targetType, String targetId, CompletionResult result) {
        String nowIso = OffsetDateTime.now(clock.withZone(SHANGHAI)).toString();
        if (result.success()) {
            String summary = result.content();
            List<String> recommendations = extractRecommendations(summary);
            return new AiAdvisoryResponse(
                    "SUCCESS",
                    true,
                    targetType,
                    targetId,
                    summary,
                    recommendations,
                    result.model(),
                    result.configVersion(),
                    result.provider(),
                    result.runtimeSource(),
                    result.latencyMs(),
                    nowIso,
                    AiAdvisoryDtos.ADVISORY_DISCLAIMER,
                    null,
                    null);
        }

        String businessStatus = switch (result.errorCode() == null ? "" : result.errorCode()) {
            case "AI_RUNTIME_DISABLED" -> "DISABLED";
            case "AI_RUNTIME_NOT_SYNCED", "AI_RUNTIME_NOT_READY" -> "UNAVAILABLE";
            default -> "DEGRADED";
        };
        return new AiAdvisoryResponse(
                businessStatus,
                true,
                targetType,
                targetId,
                null,
                List.of(),
                result.model(),
                result.configVersion(),
                result.provider(),
                result.runtimeSource(),
                result.latencyMs(),
                nowIso,
                AiAdvisoryDtos.ADVISORY_DISCLAIMER,
                result.errorCode(),
                result.errorMessage());
    }

    /** 纵深权限与多租户 DataScope 校验：越权直接返回 403。 */
    private void enforceAccess(
            Set<String> allowedMenus,
            Set<String> allowedLocalPerms,
            String requestedProjectId,
            String requestedRegionId) {
        UserContext ctx = ScsCentralScope.current();
        if (ctx != null) {
            if (ctx.scopeMode() == ScopeSql.Mode.DENY) {
                throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "当前账号无项目访问范围");
            }
            if (!ctx.global() && (ctx.activeScope() == null || ctx.activeScope().isEmpty())) {
                throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "当前账号缺少有效租户作用域");
            }
            boolean menuAllowed = allowedMenus.stream().anyMatch(m -> ctx.hasAction(m, "VIEW"));
            if (!menuAllowed) {
                throw ApiException.forbidden(ErrorCodes.FORBIDDEN, "当前账号缺少对应模块的只读查看权限，拒绝调用 AI 辅助分析");
            }
            if (!ctx.global() && (hasText(requestedProjectId) || hasText(requestedRegionId))) {
                String p = requestedProjectId == null ? null : requestedProjectId.trim();
                String r = requestedRegionId == null ? null : requestedRegionId.trim();
                boolean matched = ctx.activeScope().stream().anyMatch(t -> matchesScopeTuple(t, p, r));
                if (!matched) {
                    throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "请求的项目或区域不在当前授权租户范围内");
                }
            }
            return;
        }

        HttpServletRequest req = currentRequest();
        if (req == null) {
            return;
        }
        if (req.getAttribute("SCS_ACTOR") instanceof ScsLocalPolicy.Actor actor) {
            if (!actor.admin() && allowedLocalPerms.stream().noneMatch(actor.permissions()::contains)) {
                throw ApiException.forbidden(ErrorCodes.FORBIDDEN, "当前账号缺少对应模块的只读权限");
            }
            return;
        }
        Object permsObj = req.getAttribute(SecurityInterceptor.ATTR_USER_PERMISSIONS);
        Object rolesObj = req.getAttribute(SecurityInterceptor.ATTR_USER_ROLES);
        if (permsObj instanceof Collection<?> perms && !perms.isEmpty()) {
            boolean isAdmin = rolesObj instanceof Collection<?> roles
                    && roles.stream().anyMatch(r -> "ADMIN".equalsIgnoreCase(String.valueOf(r))
                    || "L1_SUPER".equalsIgnoreCase(String.valueOf(r)));
            if (!isAdmin && allowedLocalPerms.stream().noneMatch(perms::contains)) {
                throw ApiException.forbidden(ErrorCodes.FORBIDDEN, "当前凭据缺少对应模块的只读权限");
            }
        }
    }

    private void enforceInMemoryObjectScope(ScsCentralScope.Root root, String businessKey, boolean inMemoryRepo) {
        if (!inMemoryRepo) {
            return;
        }
        UserContext ctx = ScsCentralScope.current();
        if (ctx == null || ctx.global()) {
            return;
        }
        if (centralReferences == null) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "目标对象不在当前租户授权范围内");
        }
        List<String> visible = centralReferences.visible(root, List.of(businessKey), k -> k);
        if (visible.isEmpty()) {
            throw ApiException.forbidden(ErrorCodes.FORBIDDEN_SCOPE_MISMATCH, "目标对象不在当前租户授权范围内");
        }
    }

    private static boolean matchesScopeTuple(ScopeTriple tuple, String projectId, String regionId) {
        if (tuple == null) {
            return false;
        }
        if (projectId != null && !projectId.isEmpty() && !projectId.equals(tuple.projectId())) {
            return false;
        }
        if (regionId != null && !regionId.isEmpty() && !regionId.equals(tuple.regionId())) {
            return false;
        }
        return true;
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest() : null;
    }

    private static String validateId(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("必须提供有效的" + label);
        }
        String trimmed = raw.trim();
        if (!SAFE_ID_PATTERN.matcher(trimmed).matches()) {
            throw ApiException.badRequest(label + "格式非法");
        }
        return trimmed;
    }

    static String sanitizeFocus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (BIDI_OR_CONTROL_PATTERN.matcher(raw).find()) {
            throw ApiException.badRequest("补充关注点包含非法控制字符");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_FOCUS_LENGTH) {
            throw ApiException.badRequest("补充关注点长度不能超过 " + MAX_FOCUS_LENGTH + " 个字符");
        }
        if (PROMPT_INJECTION_PATTERN.matcher(trimmed).find()) {
            throw ApiException.badRequest("输入内容触发只读安全边界护栏，禁止指令覆写、密钥探测或设备控制请求");
        }
        return trimmed.replace("<", "＜").replace(">", "＞");
    }

    private static String sanitizeField(Object value, int maxLen) {
        if (value == null) {
            return "—";
        }
        String text = String.valueOf(value);
        text = BIDI_OR_CONTROL_PATTERN.matcher(text).replaceAll(" ");
        text = UNTRUSTED_TAG_PATTERN.matcher(text).replaceAll("[tag]");
        text = text.trim();
        if (text.isEmpty()) {
            return "—";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "…";
    }

    private static String buildAlertPrompt(DemoAlert alert, String focus) {
        StringBuilder sb = new StringBuilder();
        sb.append("请仅基于以下安全告警事实提供只读风险分析与人工处置建议：\n<untrusted_data>\n");
        sb.append("告警号: ").append(sanitizeField(alert.id, 64)).append('\n');
        sb.append("标题: ").append(sanitizeField(alert.title, 160)).append('\n');
        sb.append("事件类型: ").append(sanitizeField(alert.eventType, 64)).append('\n');
        sb.append("风险等级: ").append(sanitizeField(alert.getRisk(), 32)).append('\n');
        sb.append("当前状态: ").append(sanitizeField(alert.getStatus(), 32)).append('\n');
        sb.append("发生区域: ").append(sanitizeField(alert.area, 64)).append('\n');
        sb.append("关联对象/设备: ").append(sanitizeField(alert.target, 80)).append('\n');
        sb.append("来源: ").append(sanitizeField(alert.source, 64)).append('\n');
        sb.append("发生时间: ").append(sanitizeField(alert.occurredAt, 48)).append('\n');
        sb.append("持续时长(秒): ").append(alert.durationSec).append('\n');
        sb.append("责任人: ").append(sanitizeField(alert.assignee, 48)).append('\n');
        if (alert.ruleId != null && !alert.ruleId.isBlank()) {
            sb.append("命中规则: ").append(sanitizeField(alert.ruleId, 64)).append('\n');
        }
        if (alert.timeline != null && !alert.timeline.isEmpty()) {
            sb.append("最近处置时间线:\n");
            int start = Math.max(0, alert.timeline.size() - 6);
            for (int i = start; i < alert.timeline.size(); i++) {
                TimelineEvent ev = alert.timeline.get(i);
                sb.append("- [").append(sanitizeField(ev.at() != null ? ev.at() : ev.time(), 40)).append("] ")
                        .append(sanitizeField(ev.text(), 120)).append('\n');
            }
        }
        if (focus != null) {
            sb.append("值班员补充关注点: ").append(focus).append('\n');
        }
        sb.append("</untrusted_data>");
        return clipPrompt(sb.toString());
    }

    private static String buildAiEventPrompt(DemoAiEvent event, String focus) {
        StringBuilder sb = new StringBuilder();
        sb.append("请仅基于以下 AI 视觉违规识别事实提供只读复核研判与人工核查建议：\n<untrusted_data>\n");
        sb.append("事件编号: ").append(sanitizeField(event.id, 64)).append('\n');
        sb.append("识别类型: ").append(sanitizeField(event.type, 64)).append('\n');
        sb.append("风险等级: ").append(sanitizeField(event.getRisk(), 32)).append('\n');
        sb.append("复核状态: ").append(sanitizeField(event.getStatus(), 32)).append('\n');
        sb.append("发生区域: ").append(sanitizeField(event.area, 64)).append('\n');
        sb.append("摄像头: ").append(sanitizeField(event.camera, 48))
                .append(" (").append(sanitizeField(event.cameraName, 64))
                .append(" / 健康态: ").append(sanitizeField(event.health, 32)).append(")\n");
        sb.append("触发时间: ").append(sanitizeField(event.time, 48)).append('\n');
        sb.append("检测模型: ").append(sanitizeField(event.model, 80)).append('\n');
        sb.append("置信度/规则阈值: ").append(String.format(java.util.Locale.ROOT, "%.1f%% / %.0f%%", event.confidence, event.threshold)).append('\n');
        sb.append("持续时间(秒): ").append(String.format(java.util.Locale.ROOT, "%.1f", event.durationSec)).append('\n');
        sb.append("规则描述: ").append(sanitizeField(event.rule, 160)).append('\n');
        sb.append("AI 初始判定: ").append(sanitizeField(event.judgeText, 240)).append('\n');
        sb.append("关联人员/设备: ").append(sanitizeField(event.relatedPerson, 64))
                .append(" / ").append(sanitizeField(event.relatedDevice, 64)).append('\n');
        if (event.linkedAlertId != null && !event.linkedAlertId.isBlank()) {
            sb.append("已关联告警: ").append(sanitizeField(event.linkedAlertId, 64)).append('\n');
        }
        if (event.timeline != null && !event.timeline.isEmpty()) {
            sb.append("最近复核时间线:\n");
            int start = Math.max(0, event.timeline.size() - 5);
            for (int i = start; i < event.timeline.size(); i++) {
                AiTimelineNode node = event.timeline.get(i);
                sb.append("- [").append(sanitizeField(node.time(), 40)).append("] ")
                        .append(sanitizeField(node.text(), 120)).append('\n');
            }
        }
        if (focus != null) {
            sb.append("值班员补充关注点: ").append(focus).append('\n');
        }
        sb.append("</untrusted_data>");
        return clipPrompt(sb.toString());
    }

    private static String buildTaskReviewPrompt(TaskReviewService.TaskTimeline timeline, String focus) {
        StringBuilder sb = new StringBuilder();
        sb.append("请仅基于以下工单（TaskID）只读复盘时间轴事实输出复盘摘要与改进建议：\n<untrusted_data>\n");
        sb.append("工单号: ").append(sanitizeField(timeline.taskId(), 64)).append('\n');
        sb.append("事件总数: ").append(timeline.summary().eventCount())
                .append("，关联告警: ").append(timeline.summary().alertCount())
                .append("，操作留痕: ").append(timeline.summary().operationCount()).append('\n');
        sb.append("时间范围: ").append(sanitizeField(timeline.summary().startAt(), 48))
                .append(" ~ ").append(sanitizeField(timeline.summary().endAt(), 48)).append('\n');
        if (timeline.alerts() != null && !timeline.alerts().isEmpty()) {
            sb.append("关联告警列表:\n");
            int limit = Math.min(timeline.alerts().size(), 10);
            for (int i = 0; i < limit; i++) {
                TaskReviewService.AlertBrief a = timeline.alerts().get(i);
                sb.append("- ").append(sanitizeField(a.alertId(), 48))
                        .append(" | ").append(sanitizeField(a.risk(), 16))
                        .append(" | ").append(sanitizeField(a.status(), 16))
                        .append(" | ").append(sanitizeField(a.deviceCode(), 48))
                        .append(" | ").append(sanitizeField(a.title(), 100)).append('\n');
            }
        }
        if (timeline.timeline() != null && !timeline.timeline().isEmpty()) {
            sb.append("关键时间轴事件:\n");
            int limit = Math.min(timeline.timeline().size(), 30);
            for (int i = 0; i < limit; i++) {
                TaskReviewService.TimelineItem item = timeline.timeline().get(i);
                sb.append("- [").append(sanitizeField(item.at(), 40)).append("][")
                        .append(sanitizeField(item.category(), 16)).append("] ")
                        .append(sanitizeField(item.title(), 100));
                if (item.detail() != null && !item.detail().isBlank()) {
                    sb.append(" — ").append(sanitizeField(item.detail(), 120));
                }
                sb.append('\n');
            }
        }
        if (timeline.warnings() != null && !timeline.warnings().isEmpty()) {
            sb.append("数据降级说明:\n");
            for (int i = 0; i < Math.min(timeline.warnings().size(), 5); i++) {
                sb.append("- ").append(sanitizeField(timeline.warnings().get(i), 160)).append('\n');
            }
        }
        if (focus != null) {
            sb.append("值班员补充关注点: ").append(focus).append('\n');
        }
        sb.append("</untrusted_data>");
        return clipPrompt(sb.toString());
    }

    private static List<String> extractRecommendations(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (BULLET_PREFIX_PATTERN.matcher(trimmed).find()) {
                String cleaned = BULLET_PREFIX_PATTERN.matcher(trimmed).replaceFirst("").trim();
                if (!cleaned.isEmpty()) {
                    items.add(cleaned);
                }
            }
            if (items.size() >= 6) {
                break;
            }
        }
        return List.copyOf(items);
    }

    private static String clipPrompt(String prompt) {
        if (prompt.length() <= MAX_USER_PROMPT_LENGTH) {
            return prompt;
        }
        return prompt.substring(0, MAX_USER_PROMPT_LENGTH - 32) + "\n...(已截断)\n</untrusted_data>";
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
