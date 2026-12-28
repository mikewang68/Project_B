package com.bdemo.sys.ai;

import com.bdemo.sys.common.BizException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SYS 动态 AI 密钥与模型运行时配置服务（独立密文表 sys.sys_ai_credential）。
 *
 * 契约特性：
 * 1. 支持 GLOBAL -> PROJECT -> REGION_SYSTEM 三层字段级继承合并（下层留空 apiKey 自动继承上层密钥）；
 * 2. 管理口 GET 永不返回明文 apiKey，仅返回 apiKeyConfigured / apiKeyMasked / apiKeyLast4 / version；
 * 3. 内部同步专口 GET /internal/ai-runtime 支持 sinceVersion 增量轮询：版本未变时返回 changed=false 且不传输 apiKey；
 * 4. 任意作用域增/改/删均通过全局单调修订号递增，确保分层覆盖与删除回退永不出现版本倒退；
 * 5. 测试连通性内置 SSRF 防护，仅允许已登记内网 AI 代理或公网 HTTPS 端点，拒绝内网库/元数据/回环探测。
 */
@Service
public class AiCredentialService {

    private static final Set<String> VALID_SCOPES = Set.of("GLOBAL", "PROJECT", "REGION_SYSTEM");
    private static final Set<String> VALID_SUBSYSTEMS = Set.of("PSMS", "WMS", "EHMS", "SCS", "DTS");
    private static final Set<String> VALID_PROVIDERS = Set.of(
            "openai-compatible", "openai", "dashscope", "deepseek", "vllm", "qwen-local", "custom");
    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final AiCredentialCrypto crypto;
    private final JdbcTemplate db;
    private final Set<String> testAllowedInternalHosts;
    private final HttpClient testHttp = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Autowired
    public AiCredentialService(
            AiCredentialCrypto crypto,
            @Autowired(required = false) JdbcTemplate db,
            @Value("${sys.ai.test-allowed-hosts:wms-agent-model-proxy,wms-agent-model-proxy.bpoc-cloud.svc.cluster.local,ai-model-proxy,ai-model-proxy.bpoc-cloud.svc.cluster.local}")
            String allowedHostsRaw) {
        this.crypto = crypto;
        this.db = db;
        Set<String> hosts = new LinkedHashSet<>();
        if (allowedHostsRaw != null) {
            for (String h : allowedHostsRaw.split(",")) {
                if (h != null && !h.isBlank()) hosts.add(h.trim().toLowerCase(Locale.ROOT));
            }
        }
        this.testAllowedInternalHosts = hosts;
    }

    public record SaveRequest(
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode,
            Boolean enabled,
            String provider,
            String baseUrl,
            String model,
            Double temperature,
            Integer maxTokens,
            Integer timeoutMs,
            Integer timeoutSeconds,
            String systemPrompt,
            String apiKey,
            Boolean clearApiKey) {}

    public record TestRequest(
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode,
            String baseUrl,
            String model,
            String apiKey,
            Integer timeoutSeconds) {}

    public record SaveOutcome(
            Map<String, Object> adminView,
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode,
            List<String> changedFields,
            String apiKeyMasked,
            long version) {}

    public record DeleteOutcome(
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode,
            long version) {}

    private record CredRow(
            String id,
            String scopeKind,
            String projectId,
            String regionId,
            String subsystemCode,
            boolean enabled,
            String provider,
            String baseUrl,
            String model,
            Double temperature,
            Integer maxTokens,
            Integer timeoutMs,
            String systemPrompt,
            String apiKeyCiphertext,
            String apiKeyIv,
            String apiKeyLast4,
            String apiKeyMasked,
            long keyVersion,
            String updatedBy,
            LocalDateTime updatedAt) {

        String scopeAad() {
            return (scopeKind == null ? "GLOBAL" : scopeKind) + "|"
                    + (projectId == null ? "" : projectId) + "|"
                    + (regionId == null ? "" : regionId) + "|"
                    + (subsystemCode == null ? "" : subsystemCode);
        }

        boolean hasCiphertext() {
            return apiKeyCiphertext != null && !apiKeyCiphertext.isBlank();
        }
    }

    /** 前端管理页只读查询：永不返回明文 apiKey。 */
    public Map<String, Object> getAdminView(String rawScopeKind, String projectId, String regionId, String subsystemCode) {
        requireDb();
        String scopeKind = normalizeScopeKind(rawScopeKind);
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        String s = cleanSubsystem(subsystemCode);
        validateScopeShape(scopeKind, p, r, s);

        CredRow exact = findExactRow(scopeKind, p, r, s);
        Map<String, Object> effective = buildEffectiveInternal(p, r, s, false);
        List<Map<String, Object>> configuredScopes = listConfiguredScopeSummaries();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scopeKind", scopeKind);
        out.put("projectId", p);
        out.put("regionId", r);
        out.put("subsystemCode", s);
        out.put("hasOverride", exact != null);
        out.put("masterKeyReady", crypto.isMasterKeyReady());

        if (exact != null) {
            out.put("enabled", exact.enabled());
            out.put("provider", exact.provider());
            out.put("baseUrl", exact.baseUrl() == null ? "" : exact.baseUrl());
            out.put("model", exact.model() == null ? "" : exact.model());
            out.put("temperature", exact.temperature());
            out.put("maxTokens", exact.maxTokens());
            out.put("timeoutMs", exact.timeoutMs());
            out.put("timeoutSeconds", exact.timeoutMs() == null ? null : Math.max(1, (int) Math.round(exact.timeoutMs() / 1000.0)));
            out.put("systemPrompt", exact.systemPrompt() == null ? "" : exact.systemPrompt());
            out.put("apiKeyConfigured", exact.hasCiphertext());
            out.put("apiKeyMasked", exact.apiKeyMasked() == null ? "" : exact.apiKeyMasked());
            out.put("apiKeyLast4", exact.apiKeyLast4() == null ? "" : exact.apiKeyLast4());
            out.put("version", exact.keyVersion());
            out.put("updatedBy", exact.updatedBy());
            out.put("updatedAt", formatTs(exact.updatedAt()));
        } else {
            // 无当前层覆盖行时，前端表单用生效继承值作为展示基准，并明确标记 hasOverride=false
            out.put("enabled", effective.get("enabled"));
            out.put("provider", effective.get("provider"));
            out.put("baseUrl", effective.get("baseUrl"));
            out.put("model", effective.get("model"));
            out.put("temperature", effective.get("temperature"));
            out.put("maxTokens", effective.get("maxTokens"));
            out.put("timeoutMs", effective.get("timeoutMs"));
            out.put("timeoutSeconds", effective.get("timeoutSeconds"));
            out.put("systemPrompt", effective.get("systemPrompt"));
            out.put("apiKeyConfigured", effective.get("apiKeyConfigured"));
            out.put("apiKeyMasked", effective.get("apiKeyMasked"));
            out.put("apiKeyLast4", effective.get("apiKeyLast4"));
            out.put("version", effective.get("version"));
            out.put("updatedBy", null);
            out.put("updatedAt", effective.get("updatedAt"));
        }

        out.put("effective", effective);
        out.put("configuredScopes", configuredScopes);
        return out;
    }

    /** 仅限内部子系统机器令牌调用：返回按分层合并后的运行时明文凭据（支持 sinceVersion 增量跳过）。 */
    public Map<String, Object> resolveInternalRuntime(String projectId, String regionId, String subsystemCode, Long sinceVersion) {
        requireDb();
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        String s = cleanSubsystem(subsystemCode);
        long globalMaxVersion = queryGlobalMaxVersion();
        if (sinceVersion != null && sinceVersion == globalMaxVersion && globalMaxVersion > 0) {
            Map<String, Object> meta = buildEffectiveInternal(p, r, s, false);
            Map<String, Object> unchanged = new LinkedHashMap<>();
            unchanged.put("changed", false);
            unchanged.put("version", globalMaxVersion);
            unchanged.put("updatedAt", meta.get("updatedAt"));
            unchanged.put("effectiveScope", meta.get("effectiveScope"));
            return unchanged;
        }
        Map<String, Object> merged = buildEffectiveInternal(p, r, s, true);
        merged.put("changed", true);
        merged.put("version", Math.max(globalMaxVersion, ((Number) merged.getOrDefault("version", 0L)).longValue()));
        return merged;
    }

    /** L1 管理员保存/更新任意作用域的 AI 配置与加密密钥。 */
    @Transactional
    public SaveOutcome saveConfig(SaveRequest req, String operatorUsername) {
        requireDb();
        if (req == null) throw BizException.badRequest("请求体不能为空");
        String scopeKind = normalizeScopeKind(req.scopeKind());
        String p = cleanId(req.projectId());
        String r = cleanId(req.regionId());
        String s = cleanSubsystem(req.subsystemCode());
        validateScopeShape(scopeKind, p, r, s);

        CredRow existing = findExactRow(scopeKind, p, r, s);

        boolean enabled = req.enabled() != null ? req.enabled() : (existing != null ? existing.enabled() : true);
        String provider = normalizeProvider(req.provider(), existing != null ? existing.provider() : "openai-compatible");
        String baseUrl = normalizeBaseUrl(req.baseUrl(), existing != null ? existing.baseUrl() : null, "GLOBAL".equals(scopeKind));
        String model = normalizeText(req.model(), 128, existing != null ? existing.model() : null);
        Double temperature = normalizeTemperature(req.temperature(), existing != null ? existing.temperature() : ("GLOBAL".equals(scopeKind) ? 0.2 : null));
        Integer maxTokens = normalizeMaxTokens(req.maxTokens(), existing != null ? existing.maxTokens() : ("GLOBAL".equals(scopeKind) ? 1000 : null));
        Integer timeoutMs = normalizeTimeoutMs(req.timeoutMs(), req.timeoutSeconds(), existing != null ? existing.timeoutMs() : ("GLOBAL".equals(scopeKind) ? 55000 : null));
        String systemPrompt = normalizeSystemPrompt(req.systemPrompt(), existing != null ? existing.systemPrompt() : null);

        String aad = scopeAad(scopeKind, p, r, s);
        String nextCt = existing != null ? existing.apiKeyCiphertext() : null;
        String nextIv = existing != null ? existing.apiKeyIv() : null;
        String nextLast4 = existing != null ? existing.apiKeyLast4() : null;
        String nextMasked = existing != null ? existing.apiKeyMasked() : null;
        boolean keyChanged = false;

        if (Boolean.TRUE.equals(req.clearApiKey())) {
            nextCt = null;
            nextIv = null;
            nextLast4 = null;
            nextMasked = null;
            keyChanged = existing != null && existing.hasCiphertext();
        } else if (req.apiKey() != null && !req.apiKey().isBlank()) {
            AiCredentialCrypto.EncryptedKey enc = crypto.encrypt(req.apiKey(), aad);
            nextCt = enc.ciphertextBase64();
            nextIv = enc.ivBase64();
            nextLast4 = enc.last4();
            nextMasked = enc.masked();
            keyChanged = true;
        }

        List<String> changedFields = new ArrayList<>();
        if (existing == null || existing.enabled() != enabled) changedFields.add("enabled");
        if (existing == null || !Objects.equals(existing.provider(), provider)) changedFields.add("provider");
        if (existing == null || !Objects.equals(existing.baseUrl(), baseUrl)) changedFields.add("baseUrl");
        if (existing == null || !Objects.equals(existing.model(), model)) changedFields.add("model");
        if (existing == null || !Objects.equals(existing.temperature(), temperature)) changedFields.add("temperature");
        if (existing == null || !Objects.equals(existing.maxTokens(), maxTokens)) changedFields.add("maxTokens");
        if (existing == null || !Objects.equals(existing.timeoutMs(), timeoutMs)) changedFields.add("timeoutMs");
        if (existing == null || !Objects.equals(existing.systemPrompt(), systemPrompt)) changedFields.add("systemPrompt");
        if (keyChanged) changedFields.add(Boolean.TRUE.equals(req.clearApiKey()) ? "apiKey(cleared)" : "apiKey");

        long nextVersion = nextGlobalRevision();
        LocalDateTime now = LocalDateTime.now();
        String actor = operatorUsername == null || operatorUsername.isBlank() ? "system" : operatorUsername.trim();

        if (existing == null) {
            String id = "GLOBAL".equals(scopeKind)
                    ? "ai-cred-global"
                    : "aic-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            db.update(
                    "INSERT INTO sys.sys_ai_credential ("
                            + "id, scope_kind, project_id, region_id, subsystem_code, "
                            + "enabled, provider, base_url, model, temperature, max_tokens, timeout_ms, system_prompt, "
                            + "api_key_ciphertext, api_key_iv, api_key_last4, api_key_masked, "
                            + "key_version, updated_by, created_at, updated_at"
                            + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    id, scopeKind, p, r, s,
                    enabled, provider, baseUrl, model, temperature, maxTokens, timeoutMs, systemPrompt,
                    nextCt, nextIv, nextLast4, nextMasked,
                    nextVersion, actor, Timestamp.valueOf(now), Timestamp.valueOf(now));
        } else {
            db.update(
                    "UPDATE sys.sys_ai_credential SET "
                            + "enabled=?, provider=?, base_url=?, model=?, temperature=?, max_tokens=?, timeout_ms=?, system_prompt=?, "
                            + "api_key_ciphertext=?, api_key_iv=?, api_key_last4=?, api_key_masked=?, "
                            + "key_version=?, updated_by=?, updated_at=? WHERE id=?",
                    enabled, provider, baseUrl, model, temperature, maxTokens, timeoutMs, systemPrompt,
                    nextCt, nextIv, nextLast4, nextMasked,
                    nextVersion, actor, Timestamp.valueOf(now), existing.id());
        }

        // 若保存的是下层作用域，也确保全局最大版本号单调前进（本行已拿 nextVersion）
        Map<String, Object> view = getAdminView(scopeKind, p, r, s);
        return new SaveOutcome(
                view,
                scopeKind,
                p,
                r,
                s,
                changedFields.isEmpty() ? List.of("touch") : changedFields,
                nextMasked == null ? "" : nextMasked,
                nextVersion);
    }

    /** 撤销 PROJECT / REGION_SYSTEM 覆盖行，恢复继承上层配置，同时单调推进 GLOBAL 版本号触发子系统刷新。 */
    @Transactional
    public DeleteOutcome deleteScopedOverride(String rawScopeKind, String projectId, String regionId, String subsystemCode, String operatorUsername) {
        requireDb();
        String scopeKind = normalizeScopeKind(rawScopeKind);
        if ("GLOBAL".equals(scopeKind)) {
            throw BizException.badRequest("全局默认 AI 配置不可删除，请使用编辑或停用开关");
        }
        String p = cleanId(projectId);
        String r = cleanId(regionId);
        String s = cleanSubsystem(subsystemCode);
        validateScopeShape(scopeKind, p, r, s);

        CredRow existing = findExactRow(scopeKind, p, r, s);
        if (existing == null) {
            throw BizException.notFound("当前作用域不存在待撤销的 AI 覆盖配置");
        }
        db.update("DELETE FROM sys.sys_ai_credential WHERE id = ?", existing.id());

        // 推进 GLOBAL 版本号，确保删除覆盖后所有子系统 sinceVersion 立即检测到变化
        long nextVersion = nextGlobalRevision();
        db.update(
                "UPDATE sys.sys_ai_credential SET key_version = ?, updated_by = ?, updated_at = ? WHERE scope_kind = 'GLOBAL'",
                nextVersion,
                operatorUsername == null ? "system" : operatorUsername,
                Timestamp.valueOf(LocalDateTime.now()));
        return new DeleteOutcome(scopeKind, p, r, s, nextVersion);
    }

    /** 测试模型端点连通性（带严格 SSRF 防护，严禁回显任何明文密钥）。 */
    public Map<String, Object> testConnectivity(TestRequest req) {
        requireDb();
        String scopeKind = normalizeScopeKind(req == null ? null : req.scopeKind());
        String p = cleanId(req == null ? null : req.projectId());
        String r = cleanId(req == null ? null : req.regionId());
        String s = cleanSubsystem(req == null ? null : req.subsystemCode());
        if (!"GLOBAL".equals(scopeKind)) {
            validateScopeShape(scopeKind, p, r, s);
        }

        Map<String, Object> effective = buildEffectiveInternal(p, r, s, true);
        String targetBase = (req != null && req.baseUrl() != null && !req.baseUrl().isBlank())
                ? normalizeBaseUrl(req.baseUrl(), null, true)
                : String.valueOf(effective.getOrDefault("baseUrl", ""));
        if (targetBase == null || targetBase.isBlank()) {
            throw BizException.badRequest("请先填写模型接口地址 baseUrl");
        }
        String apiKey = (req != null && req.apiKey() != null && !req.apiKey().isBlank())
                ? req.apiKey().trim()
                : String.valueOf(effective.getOrDefault("apiKey", ""));
        String targetModel = (req != null && req.model() != null && !req.model().isBlank())
                ? req.model().trim()
                : String.valueOf(effective.getOrDefault("model", ""));

        URI modelsUri = buildSafeModelsUri(targetBase);
        int timeoutSec = (req != null && req.timeoutSeconds() != null && req.timeoutSeconds() >= 2 && req.timeoutSeconds() <= 20)
                ? req.timeoutSeconds()
                : 8;

        long t0 = System.nanoTime();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("testedUrl", modelsUri.toString());
        result.put("targetModel", targetModel);
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(modelsUri)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Accept", "application/json")
                    .GET();
            if (apiKey != null && !apiKey.isBlank()) {
                rb.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = testHttp.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            long elapsedMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
            int status = resp.statusCode();
            result.put("reachable", status >= 200 && status < 300);
            result.put("httpStatus", status);
            result.put("latencyMs", elapsedMs);
            String body = resp.body() == null ? "" : resp.body();
            if (status >= 200 && status < 300) {
                boolean modelMatched = !targetModel.isBlank() && body.contains(targetModel);
                result.put("modelMatched", modelMatched);
                result.put("message", modelMatched
                        ? "模型服务连通正常，且在 /models 列表中匹配到「" + targetModel + "」"
                        : "模型服务 /models 返回 200 连通正常");
            } else if (status == 401 || status == 403) {
                result.put("message", "端点网络可达，但鉴权失败（HTTP " + status + "，请检查 API 密钥是否正确）");
            } else {
                result.put("message", "端点返回 HTTP " + status);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            result.put("reachable", false);
            result.put("httpStatus", 0);
            result.put("latencyMs", Math.max(1L, (System.nanoTime() - t0) / 1_000_000L));
            result.put("message", "连通性测试被中断");
        } catch (Exception ex) {
            result.put("reachable", false);
            result.put("httpStatus", 0);
            result.put("latencyMs", Math.max(1L, (System.nanoTime() - t0) / 1_000_000L));
            result.put("message", "连接失败：" + sanitizeError(ex.getClass().getSimpleName() + ": " + ex.getMessage(), apiKey));
        }
        return result;
    }

    /** SSRF 严格白名单校验，防止通过 test 探测 K8s 内部服务、元数据或数据库端口。 */
    URI buildSafeModelsUri(String rawBaseUrl) {
        URI uri;
        try {
            uri = URI.create(rawBaseUrl.trim());
        } catch (Exception e) {
            throw BizException.badRequest("模型接口地址 URL 格式无效");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw BizException.badRequest("模型接口地址仅支持 http 或 https 协议");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isBlank()) {
            throw BizException.badRequest("模型接口地址禁止携带内嵌账号密码");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().trim().toLowerCase(Locale.ROOT);
        if (host.isBlank()) {
            throw BizException.badRequest("模型接口地址缺少有效主机名");
        }

        boolean explicitlyAllowedInternal = testAllowedInternalHosts.contains(host);
        if (!explicitlyAllowedInternal) {
            if ("localhost".equals(host) || host.endsWith(".local") || host.endsWith(".internal")) {
                throw BizException.forbidden("为防止 SSRF，禁止测试未在白名单中的集群/内网主机：" + host);
            }
            if (!"https".equals(scheme)) {
                throw BizException.forbidden("非白名单内网代理地址仅允许通过 HTTPS 访问外部模型端点");
            }
            try {
                for (InetAddress addr : InetAddress.getAllByName(host)) {
                    if (addr.isAnyLocalAddress()
                            || addr.isLoopbackAddress()
                            || addr.isLinkLocalAddress()
                            || addr.isSiteLocalAddress()
                            || addr.isMulticastAddress()) {
                        throw BizException.forbidden("为防止 SSRF，禁止访问未登记的私有/本地地址：" + host);
                    }
                }
            } catch (BizException e) {
                throw e;
            } catch (Exception e) {
                throw BizException.badRequest("模型主机 DNS 解析失败：" + host);
            }
        }

        String normalized = rawBaseUrl.trim().replaceAll("/+$", "");
        String target = normalized.endsWith("/models")
                ? normalized
                : (normalized.endsWith("/v1") ? normalized + "/models" : normalized + "/v1/models");
        return URI.create(target);
    }

    private Map<String, Object> buildEffectiveInternal(String projectId, String regionId, String subsystemCode, boolean includePlainApiKey) {
        List<CredRow> chain = new ArrayList<>();
        CredRow globalRow = findExactRow("GLOBAL", null, null, null);
        if (globalRow != null) chain.add(globalRow);
        if (projectId != null) {
            CredRow projGeneral = findExactRow("PROJECT", projectId, null, null);
            if (projGeneral != null) chain.add(projGeneral);
            if (subsystemCode != null) {
                CredRow projSub = findExactRow("PROJECT", projectId, null, subsystemCode);
                if (projSub != null) chain.add(projSub);
            }
        }
        if (projectId != null && regionId != null && subsystemCode != null) {
            CredRow regSub = findExactRow("REGION_SYSTEM", projectId, regionId, subsystemCode);
            if (regSub != null) chain.add(regSub);
        }

        boolean enabled = true;
        String provider = "openai-compatible";
        String baseUrl = "";
        String model = "";
        double temperature = 0.2;
        int maxTokens = 1000;
        int timeoutMs = 55000;
        String systemPrompt = "";
        String keyCipher = null;
        String keyIv = null;
        String keyAad = null;
        String keyLast4 = "";
        String keyMasked = "";
        long maxVer = 0L;
        LocalDateTime maxUpdatedAt = null;
        String effectiveScope = "GLOBAL";

        for (CredRow row : chain) {
            enabled = row.enabled();
            if (row.provider() != null && !row.provider().isBlank()) provider = row.provider();
            if (row.baseUrl() != null && !row.baseUrl().isBlank()) baseUrl = row.baseUrl();
            if (row.model() != null && !row.model().isBlank()) model = row.model();
            if (row.temperature() != null) temperature = row.temperature();
            if (row.maxTokens() != null) maxTokens = row.maxTokens();
            if (row.timeoutMs() != null) timeoutMs = row.timeoutMs();
            if (row.systemPrompt() != null && !row.systemPrompt().isBlank()) systemPrompt = row.systemPrompt();
            if (row.hasCiphertext()) {
                keyCipher = row.apiKeyCiphertext();
                keyIv = row.apiKeyIv();
                keyAad = row.scopeAad();
                keyLast4 = row.apiKeyLast4() == null ? "" : row.apiKeyLast4();
                keyMasked = row.apiKeyMasked() == null ? "" : row.apiKeyMasked();
            }
            if (row.keyVersion() > maxVer) maxVer = row.keyVersion();
            if (row.updatedAt() != null && (maxUpdatedAt == null || row.updatedAt().isAfter(maxUpdatedAt))) {
                maxUpdatedAt = row.updatedAt();
            }
            effectiveScope = row.scopeKind();
        }

        // 若 sys_ai_credential 未单独填写 systemPrompt，兜底读取 sys_config 中的 ai.llm.systemPrompt（保持唯一真源平滑衔接）
        if (systemPrompt.isBlank()) {
            systemPrompt = readFallbackSystemPromptFromSysConfig();
        }

        boolean keyConfigured = keyCipher != null && !keyCipher.isBlank();
        String plainApiKey = "";
        if (includePlainApiKey && keyConfigured) {
            plainApiKey = crypto.decrypt(keyCipher, keyIv, keyAad);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("provider", provider);
        out.put("baseUrl", baseUrl);
        out.put("model", model);
        if (includePlainApiKey) {
            out.put("apiKey", plainApiKey);
        }
        out.put("apiKeyConfigured", keyConfigured);
        out.put("apiKeyMasked", keyMasked);
        out.put("apiKeyLast4", keyLast4);
        out.put("temperature", temperature);
        out.put("maxTokens", maxTokens);
        out.put("timeoutMs", timeoutMs);
        out.put("timeoutSeconds", Math.max(1, (int) Math.round(timeoutMs / 1000.0)));
        out.put("systemPrompt", systemPrompt);
        out.put("version", Math.max(maxVer, queryGlobalMaxVersion()));
        out.put("updatedAt", formatTs(maxUpdatedAt));
        out.put("effectiveScope", effectiveScope);
        return out;
    }

    private List<Map<String, Object>> listConfiguredScopeSummaries() {
        List<CredRow> all = db.query(
                "SELECT id, scope_kind, project_id, region_id, subsystem_code, enabled, provider, base_url, model, "
                        + "temperature, max_tokens, timeout_ms, system_prompt, api_key_ciphertext, api_key_iv, "
                        + "api_key_last4, api_key_masked, key_version, updated_by, updated_at "
                        + "FROM sys.sys_ai_credential ORDER BY CASE scope_kind WHEN 'GLOBAL' THEN 0 WHEN 'PROJECT' THEN 1 ELSE 2 END, project_id, region_id, subsystem_code",
                this::mapRow);
        List<Map<String, Object>> out = new ArrayList<>();
        for (CredRow row : all) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("scopeKind", row.scopeKind());
            item.put("projectId", row.projectId());
            item.put("regionId", row.regionId());
            item.put("subsystemCode", row.subsystemCode());
            item.put("enabled", row.enabled());
            item.put("provider", row.provider());
            item.put("baseUrl", row.baseUrl() == null ? "" : row.baseUrl());
            item.put("model", row.model() == null ? "" : row.model());
            item.put("apiKeyConfigured", row.hasCiphertext());
            item.put("apiKeyMasked", row.apiKeyMasked() == null ? "" : row.apiKeyMasked());
            item.put("apiKeyLast4", row.apiKeyLast4() == null ? "" : row.apiKeyLast4());
            item.put("version", row.keyVersion());
            item.put("updatedBy", row.updatedBy());
            item.put("updatedAt", formatTs(row.updatedAt()));
            out.add(item);
        }
        return out;
    }

    private CredRow findExactRow(String scopeKind, String projectId, String regionId, String subsystemCode) {
        List<CredRow> rows = db.query(
                "SELECT id, scope_kind, project_id, region_id, subsystem_code, enabled, provider, base_url, model, "
                        + "temperature, max_tokens, timeout_ms, system_prompt, api_key_ciphertext, api_key_iv, "
                        + "api_key_last4, api_key_masked, key_version, updated_by, updated_at "
                        + "FROM sys.sys_ai_credential "
                        + "WHERE scope_kind = ? "
                        + "AND COALESCE(project_id, '') = COALESCE(?, '') "
                        + "AND COALESCE(region_id, '') = COALESCE(?, '') "
                        + "AND COALESCE(subsystem_code, '') = COALESCE(?, '')",
                this::mapRow,
                scopeKind, projectId, regionId, subsystemCode);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private CredRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp ts = rs.getTimestamp("updated_at");
        Object tempObj = rs.getObject("temperature");
        Double temp = tempObj == null ? null : ((Number) tempObj).doubleValue();
        Object mtObj = rs.getObject("max_tokens");
        Integer maxTokens = mtObj == null ? null : ((Number) mtObj).intValue();
        Object toObj = rs.getObject("timeout_ms");
        Integer timeoutMs = toObj == null ? null : ((Number) toObj).intValue();
        return new CredRow(
                rs.getString("id"),
                rs.getString("scope_kind"),
                rs.getString("project_id"),
                rs.getString("region_id"),
                rs.getString("subsystem_code"),
                rs.getBoolean("enabled"),
                rs.getString("provider"),
                rs.getString("base_url"),
                rs.getString("model"),
                temp,
                maxTokens,
                timeoutMs,
                rs.getString("system_prompt"),
                rs.getString("api_key_ciphertext"),
                rs.getString("api_key_iv"),
                rs.getString("api_key_last4"),
                rs.getString("api_key_masked"),
                rs.getLong("key_version"),
                rs.getString("updated_by"),
                ts == null ? null : ts.toLocalDateTime());
    }

    private long queryGlobalMaxVersion() {
        Long v = db.queryForObject("SELECT COALESCE(MAX(key_version), 0) FROM sys.sys_ai_credential", Long.class);
        return v == null ? 0L : v;
    }

    private long nextGlobalRevision() {
        try {
            Long seq = db.queryForObject("SELECT nextval('sys.sys_ai_credential_rev_seq')", Long.class);
            long curMax = queryGlobalMaxVersion();
            if (seq != null && seq > curMax) {
                return seq;
            }
            return curMax + 1L;
        } catch (Exception fallback) {
            return queryGlobalMaxVersion() + 1L;
        }
    }

    private String readFallbackSystemPromptFromSysConfig() {
        try {
            List<String> list = db.query(
                    "SELECT config_value FROM sys.sys_config WHERE config_key = 'ai.llm.systemPrompt' AND scope_kind = 'GLOBAL' LIMIT 1",
                    (rs, i) -> rs.getString(1));
            return list.isEmpty() || list.get(0) == null ? "" : list.get(0);
        } catch (Exception ignored) {
            return "";
        }
    }

    private void requireDb() {
        if (db == null) throw BizException.badRequest("当前运行模式未连接数据库，不支持 AI 密钥托管");
    }

    private static String scopeAad(String scopeKind, String p, String r, String s) {
        return scopeKind + "|" + (p == null ? "" : p) + "|" + (r == null ? "" : r) + "|" + (s == null ? "" : s);
    }

    private static String normalizeScopeKind(String raw) {
        String s = raw == null || raw.isBlank() ? "GLOBAL" : raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SCOPES.contains(s)) {
            throw BizException.badRequest("scopeKind 仅支持 GLOBAL / PROJECT / REGION_SYSTEM");
        }
        return s;
    }

    private static String cleanId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        if (!t.matches("^[A-Za-z0-9_-]{1,64}$")) {
            throw BizException.badRequest("作用域标识格式无效：" + t);
        }
        return t;
    }

    private static String cleanSubsystem(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SUBSYSTEMS.contains(t)) {
            throw BizException.badRequest("subsystemCode 仅支持 PSMS / WMS / EHMS / SCS / DTS");
        }
        return t;
    }

    private static void validateScopeShape(String scopeKind, String p, String r, String s) {
        if ("GLOBAL".equals(scopeKind)) {
            if (p != null || r != null || s != null) {
                throw BizException.badRequest("GLOBAL 作用域不能指定 projectId / regionId / subsystemCode");
            }
        } else if ("PROJECT".equals(scopeKind)) {
            if (p == null || r != null) {
                throw BizException.badRequest("PROJECT 作用域必须指定 projectId 且不能指定 regionId");
            }
        } else if ("REGION_SYSTEM".equals(scopeKind)) {
            if (p == null || r == null || s == null) {
                throw BizException.badRequest("REGION_SYSTEM 作用域必须同时指定 projectId / regionId / subsystemCode");
            }
        }
    }

    private static String normalizeProvider(String raw, String fallback) {
        String val = (raw == null || raw.isBlank()) ? (fallback == null ? "openai-compatible" : fallback) : raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PROVIDERS.contains(val)) {
            throw BizException.badRequest("不支持的 provider 类型（支持：" + String.join("/", VALID_PROVIDERS) + "）");
        }
        return val;
    }

    private static String normalizeBaseUrl(String raw, String fallback, boolean required) {
        String val = (raw == null) ? fallback : raw.trim();
        if (val == null || val.isBlank()) {
            if (required) throw BizException.badRequest("全局配置必须填写模型接口地址 baseUrl");
            return null;
        }
        if (val.length() > 512) throw BizException.badRequest("baseUrl 长度不能超过 512 字符");
        if (!val.startsWith("http://") && !val.startsWith("https://")) {
            throw BizException.badRequest("baseUrl 必须以 http:// 或 https:// 开头");
        }
        return val.replaceAll("/+$", "");
    }

    private static String normalizeText(String raw, int maxLen, String fallback) {
        if (raw == null) return fallback;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        if (t.length() > maxLen) throw BizException.badRequest("字段长度不能超过 " + maxLen + " 字符");
        return t;
    }

    private static Double normalizeTemperature(Double raw, Double fallback) {
        Double v = raw != null ? raw : fallback;
        if (v == null) return null;
        if (v < 0.0 || v > 2.0) throw BizException.badRequest("temperature 取值范围为 0.0 ~ 2.0");
        return v;
    }

    private static Integer normalizeMaxTokens(Integer raw, Integer fallback) {
        Integer v = raw != null ? raw : fallback;
        if (v == null) return null;
        if (v < 64 || v > 131072) throw BizException.badRequest("maxTokens 取值范围为 64 ~ 131072");
        return v;
    }

    private static Integer normalizeTimeoutMs(Integer rawMs, Integer rawSec, Integer fallback) {
        Integer v = rawMs;
        if (v == null && rawSec != null) v = rawSec * 1000;
        if (v == null) v = fallback;
        if (v == null) return null;
        if (v < 3000 || v > 300000) throw BizException.badRequest("超时时间取值范围为 3 ~ 300 秒（3000 ~ 300000 ms）");
        return v;
    }

    private static String normalizeSystemPrompt(String raw, String fallback) {
        if (raw == null) return fallback;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        if (t.length() > 4000) throw BizException.badRequest("systemPrompt 长度不能超过 4000 字符");
        return t;
    }

    private static String formatTs(LocalDateTime ts) {
        return ts == null ? null : ISO_FMT.format(ts);
    }

    private static String sanitizeError(String msg, String secret) {
        String out = msg == null ? "unknown error" : msg;
        if (secret != null && !secret.isBlank()) {
            out = out.replace(secret, "[REDACTED]");
        }
        return out.length() > 240 ? out.substring(0, 240) : out;
    }
}
