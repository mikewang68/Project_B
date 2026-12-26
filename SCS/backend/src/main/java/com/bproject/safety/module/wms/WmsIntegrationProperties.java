package com.bproject.safety.module.wms;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 仓储管理系统（WMS）第四阶段正式只读接口配置（{@code app.wms-integration.*}）。
 *
 * <p>默认 {@code enabled=false}、{@code baseUrl=""}、{@code jwtSecret=""}（fail-closed，
 * 零影响现有业务链路）。与本机仿真 profile（{@code psms-simulation}）彻底解耦，不限定回环地址，
 * 可直接用于 {@code server} profile 集群内网或受批准的 HTTPS 网关调用。</p>
 */
@ConfigurationProperties(prefix = "app.wms-integration")
public class WmsIntegrationProperties {

    private boolean enabled = false;
    private String projectId = "PROJECT_B";
    private String regionId = "SHEN_TIE";
    private String siteId = "SITE-ZSB-01";
    /** WMS 只读接口服务根地址（不含末尾斜杠，支持 http/https，严禁包含账号口令）。 */
    private String baseUrl = "";
    /** 独立 HS256 服务签名密钥（>=32 字节，通过 K8s Secret/环境变量注入，严禁入库或回传）。 */
    private String jwtSecret = "";
    private String jwtIssuer = "scs";
    private String jwtSubject = "svc-scs";
    private String jwtAudience = "wms";
    private String jwtScope = "wms:scs:read";
    /** 短效服务 JWT 有效期（秒），R4 规范上限 120 秒。 */
    private int jwtTtlSeconds = 120;
    /** 端到端 HTTP 超时（毫秒，含建连、响应头与响应体读取），R4 规范默认 2000ms。 */
    private int timeoutMs = 2000;
    /** 响应体最大字节数上限（默认 64KB）。 */
    private int maxResponseBytes = 64 * 1024;
    /** 钢材货位采样最大允许新鲜度（毫秒，含边界）。 */
    private long steelMaxAgeMs = 3_000L;
    /** 筒仓料位采样最大允许新鲜度（毫秒，含边界）。 */
    private long levelMaxAgeMs = 5_000L;
    /** 实时称重采样最大允许新鲜度（毫秒，含边界）。 */
    private long weightMaxAgeMs = 1_000L;
    /** 筒仓出库复磅净重允差（kg，含边界 ±60kg）。 */
    private int reweighToleranceKg = 60;
    /** 内存中保留的只读判定对账记录上限。 */
    private int maxVerdictHistory = 500;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId == null ? "" : projectId.trim();
    }

    public String getRegionId() {
        return regionId;
    }

    public void setRegionId(String regionId) {
        this.regionId = regionId == null ? "" : regionId.trim();
    }

    public String getSiteId() {
        return siteId;
    }

    public void setSiteId(String siteId) {
        this.siteId = siteId == null ? "" : siteId.trim();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
    }

    public String getJwtSecret() {
        return jwtSecret;
    }

    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret == null ? "" : jwtSecret;
    }

    public String getJwtIssuer() {
        return jwtIssuer;
    }

    public void setJwtIssuer(String jwtIssuer) {
        this.jwtIssuer = jwtIssuer == null ? "" : jwtIssuer.trim();
    }

    public String getJwtSubject() {
        return jwtSubject;
    }

    public void setJwtSubject(String jwtSubject) {
        this.jwtSubject = jwtSubject == null ? "" : jwtSubject.trim();
    }

    public String getJwtAudience() {
        return jwtAudience;
    }

    public void setJwtAudience(String jwtAudience) {
        this.jwtAudience = jwtAudience == null ? "" : jwtAudience.trim();
    }

    public String getJwtScope() {
        return jwtScope;
    }

    public void setJwtScope(String jwtScope) {
        this.jwtScope = jwtScope == null ? "" : jwtScope.trim();
    }

    public int getJwtTtlSeconds() {
        return jwtTtlSeconds;
    }

    public void setJwtTtlSeconds(int jwtTtlSeconds) {
        this.jwtTtlSeconds = jwtTtlSeconds;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(int timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public long getSteelMaxAgeMs() {
        return steelMaxAgeMs;
    }

    public void setSteelMaxAgeMs(long steelMaxAgeMs) {
        this.steelMaxAgeMs = steelMaxAgeMs;
    }

    public long getLevelMaxAgeMs() {
        return levelMaxAgeMs;
    }

    public void setLevelMaxAgeMs(long levelMaxAgeMs) {
        this.levelMaxAgeMs = levelMaxAgeMs;
    }

    public long getWeightMaxAgeMs() {
        return weightMaxAgeMs;
    }

    public void setWeightMaxAgeMs(long weightMaxAgeMs) {
        this.weightMaxAgeMs = weightMaxAgeMs;
    }

    public int getReweighToleranceKg() {
        return reweighToleranceKg;
    }

    public void setReweighToleranceKg(int reweighToleranceKg) {
        this.reweighToleranceKg = reweighToleranceKg;
    }

    public int getMaxVerdictHistory() {
        return maxVerdictHistory;
    }

    public void setMaxVerdictHistory(int maxVerdictHistory) {
        this.maxVerdictHistory = maxVerdictHistory;
    }
}
