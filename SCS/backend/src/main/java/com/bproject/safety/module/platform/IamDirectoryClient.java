package com.bproject.safety.module.platform;

import com.bproject.iam.context.ScopeTriple;
import com.bproject.iam.context.UserContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * IAM 动态项目与区域标准目录客户端（V2.2）。
 *
 * <p>对接 {@code GET /api/v1/iam/directory/projects} 与
 * {@code GET /api/v1/iam/directory/projects/{projectId}/regions}，消除前端/后端
 * 对单一项目（如 {@code PROJECT_B}）或区域（如 {@code SHEN_TIE}）的硬编码。</p>
 *
 * <p>安全边界：当调用主体绑定了非全局的中央 {@link UserContext} 时，即使后端使用服务令牌
 * {@code X-SSO-Service-Token} 查询 IAM，也会在返回前严格按 {@code allowedScopes} 裁剪，
 * 绝不向非授权项目泄露其他项目名称或区域目录。</p>
 */
@Service
public class IamDirectoryClient {
    private static final Logger log = LoggerFactory.getLogger(IamDirectoryClient.class);
    private static final String ID_REGEX = "^[A-Za-z0-9_-]{1,64}$";

    public record RegionItem(
            String projectId,
            String regionId,
            String regionName,
            String regionType,
            String status) {
    }

    public record ProjectItem(
            String projectId,
            String projectName,
            String companyName,
            String status,
            List<RegionItem> regions) {
    }

    public record ProjectDirectoryResponse(
            String source,
            String activeProjectId,
            String activeRegionId,
            List<ProjectItem> projects) {
    }

    private final String baseUrl;
    private final String serviceToken;
    private final Duration timeout;
    private final ObjectMapper mapper;
    private final HttpClient http;

    @Autowired
    public IamDirectoryClient(
            @Value("${app.security.iam-base-url:}") String baseUrl,
            @Value("${app.security.iam-service-token:}") String serviceToken,
            @Value("${app.security.iam-timeout-ms:3000}") long timeoutMs,
            ObjectMapper mapper) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        this.timeout = Duration.ofMillis(Math.max(300, Math.min(timeoutMs, 10_000)));
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    public ProjectDirectoryResponse listProjects(UserContext ctx, String bearerToken) {
        String activeProject = ctx == null ? null : ctx.projectId();
        String activeRegion = ctx == null ? null : ctx.regionId();
        if (!isConfigured()) {
            return new ProjectDirectoryResponse("CONTEXT_FALLBACK", activeProject, activeRegion, fromContext(ctx));
        }

        try {
            String url = resolvePath("/directory/projects");
            JsonNode data = fetchData(url, bearerToken);
            if (data == null || !data.isArray()) {
                return new ProjectDirectoryResponse("CONTEXT_FALLBACK", activeProject, activeRegion, fromContext(ctx));
            }
            List<ProjectItem> all = parseProjects(data);
            List<ProjectItem> filtered = filterProjectsForContext(all, ctx);
            return new ProjectDirectoryResponse("IAM", activeProject, activeRegion, filtered);
        } catch (Exception ex) {
            log.debug("IAM project directory unavailable, falling back to UserContext scopes: {}", ex.getMessage());
            return new ProjectDirectoryResponse("CONTEXT_FALLBACK", activeProject, activeRegion, fromContext(ctx));
        }
    }

    public List<RegionItem> listRegions(String projectId, UserContext ctx, String bearerToken) {
        String cleanProject = cleanId(projectId);
        if (cleanProject == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "projectId 格式无效");
        }
        if (ctx != null && !ctx.global() && !allowedProjectIds(ctx).contains(cleanProject)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权读取其他项目的区域目录");
        }

        if (!isConfigured()) {
            return regionsFromContext(cleanProject, ctx);
        }

        try {
            String url = resolvePath("/directory/projects/"
                    + URLEncoder.encode(cleanProject, StandardCharsets.UTF_8) + "/regions");
            JsonNode data = fetchData(url, bearerToken);
            if (data == null || !data.isArray()) {
                return regionsFromContext(cleanProject, ctx);
            }
            List<RegionItem> all = parseRegions(cleanProject, data);
            return filterRegionsForContext(cleanProject, all, ctx);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            log.debug("IAM region directory unavailable for project={}: {}", cleanProject, ex.getMessage());
            return regionsFromContext(cleanProject, ctx);
        }
    }

    private JsonNode fetchData(String url, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET();
        if (bearerToken != null && !bearerToken.isBlank()) {
            req.header("Authorization", "Bearer " + bearerToken.trim());
        } else if (!serviceToken.isEmpty()) {
            req.header("X-SSO-Service-Token", serviceToken);
        }

        HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            return null;
        }
        JsonNode root = mapper.readTree(resp.body());
        if (root.has("code") && root.path("code").asInt(0) != 0) {
            return null;
        }
        return root.has("data") ? root.get("data") : root;
    }

    private String resolvePath(String suffix) {
        if (baseUrl.endsWith("/api/v1/iam")) {
            return baseUrl + suffix;
        }
        return baseUrl + "/api/v1/iam" + suffix;
    }

    private List<ProjectItem> parseProjects(JsonNode array) {
        List<ProjectItem> items = new ArrayList<>();
        for (JsonNode p : array) {
            String pid = p.path("projectId").asText("");
            if (pid.isBlank()) continue;
            String pname = p.path("projectName").asText(pid);
            String company = p.path("companyName").asText("");
            String status = p.path("status").asText("ACTIVE");
            List<RegionItem> regions = p.path("regions").isArray() ? parseRegions(pid, p.path("regions")) : List.of();
            items.add(new ProjectItem(pid, pname, company, status, regions));
        }
        return items;
    }

    private List<RegionItem> parseRegions(String fallbackProjectId, JsonNode array) {
        List<RegionItem> items = new ArrayList<>();
        for (JsonNode r : array) {
            String rid = r.path("regionId").asText("");
            if (rid.isBlank()) continue;
            String pid = r.path("projectId").asText(fallbackProjectId);
            String rname = r.path("regionName").asText(rid);
            String rtype = r.path("regionType").asText("");
            String status = r.path("status").asText("ACTIVE");
            items.add(new RegionItem(pid, rid, rname, rtype, status));
        }
        return items;
    }

    private List<ProjectItem> filterProjectsForContext(List<ProjectItem> all, UserContext ctx) {
        if (ctx == null || ctx.global()) {
            return all;
        }
        Set<String> allowedProjects = allowedProjectIds(ctx);
        List<ProjectItem> result = new ArrayList<>();
        for (ProjectItem p : all) {
            if (!allowedProjects.contains(p.projectId())) {
                continue;
            }
            List<RegionItem> filteredRegions = filterRegionsForContext(p.projectId(), p.regions(), ctx);
            result.add(new ProjectItem(p.projectId(), p.projectName(), p.companyName(), p.status(), filteredRegions));
        }
        return result;
    }

    private List<RegionItem> filterRegionsForContext(String projectId, List<RegionItem> all, UserContext ctx) {
        if (ctx == null || ctx.global() || "L2_PROJECT".equals(ctx.adminLevel())) {
            return all;
        }
        Set<String> allowedRegions = allowedRegionIds(projectId, ctx);
        if (allowedRegions.isEmpty()) {
            return List.of();
        }
        return all.stream().filter(r -> allowedRegions.contains(r.regionId())).toList();
    }

    private List<ProjectItem> fromContext(UserContext ctx) {
        if (ctx == null) {
            return List.of();
        }
        Map<String, Set<String>> byProject = new LinkedHashMap<>();
        for (ScopeTriple scope : ctx.allowedScopes()) {
            if (scope.projectId() == null || scope.projectId().isBlank()) continue;
            byProject.computeIfAbsent(scope.projectId(), k -> new LinkedHashSet<>());
            if (scope.regionId() != null && !scope.regionId().isBlank()) {
                byProject.get(scope.projectId()).add(scope.regionId());
            }
        }
        if (byProject.isEmpty() && ctx.projectId() != null && !ctx.projectId().isBlank()) {
            Set<String> regs = new LinkedHashSet<>();
            if (ctx.regionId() != null && !ctx.regionId().isBlank()) {
                regs.add(ctx.regionId());
            }
            byProject.put(ctx.projectId(), regs);
        }
        List<ProjectItem> items = new ArrayList<>();
        for (var entry : byProject.entrySet()) {
            String pid = entry.getKey();
            List<RegionItem> regions = entry.getValue().stream()
                    .map(rid -> new RegionItem(pid, rid, rid, "", "ACTIVE"))
                    .toList();
            items.add(new ProjectItem(pid, pid, "", "ACTIVE", regions));
        }
        return items;
    }

    private List<RegionItem> regionsFromContext(String projectId, UserContext ctx) {
        return fromContext(ctx).stream()
                .filter(p -> projectId.equals(p.projectId()))
                .findFirst()
                .map(ProjectItem::regions)
                .orElse(List.of());
    }

    private static Set<String> allowedProjectIds(UserContext ctx) {
        Set<String> ids = new LinkedHashSet<>();
        if (ctx.projectId() != null && !ctx.projectId().isBlank()) {
            ids.add(ctx.projectId());
        }
        for (ScopeTriple t : ctx.allowedScopes()) {
            if (t.projectId() != null && !t.projectId().isBlank()) {
                ids.add(t.projectId());
            }
        }
        for (ScopeTriple t : ctx.activeScope()) {
            if (t.projectId() != null && !t.projectId().isBlank()) {
                ids.add(t.projectId());
            }
        }
        return ids;
    }

    private static Set<String> allowedRegionIds(String projectId, UserContext ctx) {
        Set<String> ids = new LinkedHashSet<>();
        if (projectId.equals(ctx.projectId()) && ctx.regionId() != null && !ctx.regionId().isBlank()) {
            ids.add(ctx.regionId());
        }
        for (ScopeTriple t : ctx.allowedScopes()) {
            if (projectId.equals(t.projectId()) && t.regionId() != null && !t.regionId().isBlank()) {
                ids.add(t.regionId());
            }
        }
        for (ScopeTriple t : ctx.activeScope()) {
            if (projectId.equals(t.projectId()) && t.regionId() != null && !t.regionId().isBlank()) {
                ids.add(t.regionId());
            }
        }
        return ids;
    }

    private static String cleanId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.matches(ID_REGEX) ? trimmed : null;
    }
}
