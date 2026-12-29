package com.bproject.safety.module.psms;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 工艺管理系统（S1 / PSMS）对接配置。
 *
 * <p>默认 {@code enabled=false}（可随时通过环境变量 {@code APP_PSMS_INTEGRATION_ENABLED=false}
 * 一键关闭并回退到未接入态）。所有服务地址、超时、范围与服务凭据均由服务端配置/环境变量注入，
 * 严禁写入前端、日志、URL 或回传单。</p>
 */
@ConfigurationProperties(prefix = "app.psms-integration")
public class PsmsIntegrationProperties {

    private boolean enabled = false;
    private String projectId = "PROJECT_B";
    private String regionId = "SHEN_TIE";
    private String siteId = "SITE-ZSB-01";
    /** 允许对接的区域编码白名单（支持 CAD 规范码与工艺简称，按配置隔离范围）。 */
    private List<String> allowedAreaCodes = new ArrayList<>(List.of(
            "A1", "A2", "B1", "B2",
            "AREA-RAIL-STEEL", "AREA-WH-STEEL", "AREA-BULK-TIPPER", "AREA-SILO-LOADING", "AREA-YARD-OPEN",
            "LOADING-A", "LOADING-B"));
    /** S1 工艺只读服务根地址（本机联调默认 http://127.0.0.1:5182，跨机须配置双方批准的联调网关）。 */
    private String processBaseUrl = "";
    /** SCS 调用 S1 只读接口的服务凭据（对应工艺侧配置 GY_SCS_READ_TOKEN）。 */
    private String processReadToken = "";
    /** S1 接收 SCS 许可撤销通知的回调地址（待会签草案，联调确认后配置）。 */
    private String revocationCallbackUrl = "";
    /** SCS 向 S1 推送撤销通知时携带的服务凭据。 */
    private String revocationCallbackToken = "";
    /** S1 调用 SCS 联锁业务接口时的服务凭据（Authorization: Bearer <token>）。 */
    private String inboundServiceToken = "";
    private int connectTimeoutMs = 2000;
    private int readTimeoutMs = 3000;
    private int permitTtlSeconds = 120;
    private int revocationMaxAttempts = 4;
    private long revocationRetryIntervalMs = 2000L;
    private long revocationAckDeadlineMs = 6000L;
    /** 传感快照允许的最大新鲜度（毫秒），超出判定为陈旧/不可判定。 */
    private long sensorMaxAgeMs = 30_000L;
    /** 原单复查 fieldVerifiedAt 允许的未来时钟容差（秒），默认 10s 保持向后兼容。 */
    private long fieldVerifiedFutureSkewSeconds = 10L;
    /** 隔离测试/安全边界：禁止将工艺围栏信号直接联动现场真实控制回路。 */
    private boolean physicalControlLinkageEnabled = false;
    /** 默认关闭：跨机/生产强制可信 HTTPS 且拒绝回环与 .invalid；仅隔离本地测试显式开启。 */
    private boolean allowLoopbackHttp = false;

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

    public List<String> getAllowedAreaCodes() {
        return allowedAreaCodes;
    }

    public void setAllowedAreaCodes(List<String> allowedAreaCodes) {
        this.allowedAreaCodes = allowedAreaCodes == null ? new ArrayList<>() : new ArrayList<>(allowedAreaCodes);
    }

    public String getProcessBaseUrl() {
        return processBaseUrl;
    }

    public void setProcessBaseUrl(String processBaseUrl) {
        this.processBaseUrl = processBaseUrl == null ? "" : processBaseUrl.trim();
    }

    public String getProcessReadToken() {
        return processReadToken;
    }

    public void setProcessReadToken(String processReadToken) {
        this.processReadToken = processReadToken == null ? "" : processReadToken.trim();
    }

    public String getRevocationCallbackUrl() {
        return revocationCallbackUrl;
    }

    public void setRevocationCallbackUrl(String revocationCallbackUrl) {
        this.revocationCallbackUrl = revocationCallbackUrl == null ? "" : revocationCallbackUrl.trim();
    }

    public String getRevocationCallbackToken() {
        return revocationCallbackToken;
    }

    public void setRevocationCallbackToken(String revocationCallbackToken) {
        this.revocationCallbackToken = revocationCallbackToken == null ? "" : revocationCallbackToken.trim();
    }

    public String getInboundServiceToken() {
        return inboundServiceToken;
    }

    public void setInboundServiceToken(String inboundServiceToken) {
        this.inboundServiceToken = inboundServiceToken == null ? "" : inboundServiceToken.trim();
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    public int getPermitTtlSeconds() {
        return permitTtlSeconds;
    }

    public void setPermitTtlSeconds(int permitTtlSeconds) {
        this.permitTtlSeconds = permitTtlSeconds;
    }

    public int getRevocationMaxAttempts() {
        return revocationMaxAttempts;
    }

    public void setRevocationMaxAttempts(int revocationMaxAttempts) {
        this.revocationMaxAttempts = revocationMaxAttempts;
    }

    public long getRevocationRetryIntervalMs() {
        return revocationRetryIntervalMs;
    }

    public void setRevocationRetryIntervalMs(long revocationRetryIntervalMs) {
        this.revocationRetryIntervalMs = revocationRetryIntervalMs;
    }

    public long getRevocationAckDeadlineMs() {
        return revocationAckDeadlineMs;
    }

    public void setRevocationAckDeadlineMs(long revocationAckDeadlineMs) {
        this.revocationAckDeadlineMs = revocationAckDeadlineMs;
    }

    public long getSensorMaxAgeMs() {
        return sensorMaxAgeMs;
    }

    public void setSensorMaxAgeMs(long sensorMaxAgeMs) {
        this.sensorMaxAgeMs = sensorMaxAgeMs;
    }

    public long getFieldVerifiedFutureSkewSeconds() {
        return fieldVerifiedFutureSkewSeconds;
    }

    public void setFieldVerifiedFutureSkewSeconds(long fieldVerifiedFutureSkewSeconds) {
        this.fieldVerifiedFutureSkewSeconds = fieldVerifiedFutureSkewSeconds;
    }

    public boolean isPhysicalControlLinkageEnabled() {
        return physicalControlLinkageEnabled;
    }

    public void setPhysicalControlLinkageEnabled(boolean physicalControlLinkageEnabled) {
        this.physicalControlLinkageEnabled = physicalControlLinkageEnabled;
    }

    public boolean isAllowLoopbackHttp() {
        return allowLoopbackHttp;
    }

    public void setAllowLoopbackHttp(boolean allowLoopbackHttp) {
        this.allowLoopbackHttp = allowLoopbackHttp;
    }
}
