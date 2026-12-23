package com.bdemo.iam.security;

import com.bdemo.iam.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * IAM ↔ SYS 安全策略与等保控制实时联动服务。
 * 优先级：1) 若配置 iam.sys-config.base-url 则通过服务令牌读取 SYS /configs/security-policy；
 *        2) 若同库存在 sys.sys_config 则直接只读加载；
 *        3) 均不可用时回退内置安全基线，绝不因配置服务不可达导致认证崩溃。
 */
@Service
public class SecurityPolicyService {

  public record Policy(
      int pwdMinLen,
      String pwdComplex,
      int loginFailLock,
      int sessionTimeoutMinutes,
      boolean singleSession,
      String source) {}

  private static final class FailRecord {
    int failures;
    Instant firstFailureAt;
    Instant lockedUntil;
  }

  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private final ConcurrentHashMap<String, FailRecord> failTracker = new ConcurrentHashMap<>();

  @Autowired(required = false)
  private JdbcTemplate db;

  @Value("${iam.sys-config.base-url:}")
  private String sysBaseUrl = "";

  @Value("${iam.sys-config.service-token:}")
  private String sysServiceToken = "";

  @Value("${iam.security-policy.default-min-len:6}")
  private int defaultMinLen = 6;

  @Value("${iam.security-policy.default-complex:不限制}")
  private String defaultComplex = "不限制";

  @Value("${iam.security-policy.default-fail-lock:5}")
  private int defaultFailLock = 5;

  @Value("${iam.security-policy.lock-minutes:15}")
  private int lockMinutes = 15;

  @Value("${iam.security-policy.default-session-timeout-minutes:120}")
  private int defaultSessionTimeoutMinutes = 120;

  @Value("${iam.security-policy.default-single-session:false}")
  private boolean defaultSingleSession = false;

  @Value("${iam.security-policy.cache-seconds:30}")
  private int cacheSeconds = 30;

  private volatile Policy cachedPolicy;
  private volatile Instant cachedAt = Instant.EPOCH;

  public Policy current() {
    Instant now = Instant.now();
    if (cachedPolicy != null && Duration.between(cachedAt, now).getSeconds() < Math.max(1, cacheSeconds)) {
      return cachedPolicy;
    }
    Policy loaded = loadFresh();
    cachedPolicy = loaded;
    cachedAt = now;
    return loaded;
  }

  public void invalidateCache() {
    cachedPolicy = null;
    cachedAt = Instant.EPOCH;
  }

  private Policy loadFresh() {
    // 合库场景优先走共享数据库 sys.sys_config（bpoc_iam_app 已授权 SELECT sys.sys_config），
    // 避免跨服务访问 NetworkPolicy 拦截导致每次缓存过期等待 HTTP 超时；HTTP 通道仅作无同库权限时的回退。
    Map<String, String> raw = loadFromSharedDb();
    String source = "SYS_DB";
    if (raw == null || raw.isEmpty()) {
      raw = loadFromSysHttp();
      source = "SYS_HTTP";
    }
    if (raw == null || raw.isEmpty()) {
      return new Policy(defaultMinLen, defaultComplex, defaultFailLock,
          defaultSessionTimeoutMinutes, defaultSingleSession, "DEFAULT");
    }
    int minLen = parseInt(raw.get("security.pwdMinLen"), defaultMinLen, 6, 32);
    String complex = raw.getOrDefault("security.pwdComplex", defaultComplex);
    int failLock = parseInt(raw.get("security.loginFailLock"), defaultFailLock, 0, 50);
    int timeout = parseInt(raw.get("session.timeout"), defaultSessionTimeoutMinutes, 5, 10080);
    boolean single = parseBool(raw.get("session.single"), defaultSingleSession);
    return new Policy(minLen, complex, failLock, timeout, single, source);
  }

  private Map<String, String> loadFromSysHttp() {
    if (sysBaseUrl == null || sysBaseUrl.isBlank()) return null;
    try {
      var req = HttpRequest.newBuilder(URI.create(sysBaseUrl.replaceAll("/$", "") + "/configs/security-policy"))
          .timeout(Duration.ofSeconds(3))
          .header("Accept", "application/json")
          .header("X-SSO-Service-Token", sysServiceToken == null ? "" : sysServiceToken)
          .GET().build();
      var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) return null;
      JsonNode root = json.readTree(resp.body());
      if (root.path("code").asInt(-1) != 0 || !root.path("data").isObject()) return null;
      Map<String, String> out = new LinkedHashMap<>();
      root.path("data").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText("")));
      return out;
    } catch (Exception ignored) {
      return null;
    }
  }

  private Map<String, String> loadFromSharedDb() {
    if (db == null) return null;
    try {
      // Split-DB PostgreSQL (e.g. bn4 iam_identity_dev without sys schema): check metadata first so
      // a missing sys.sys_config never triggers an SQL error that aborts the caller's PG transaction (25P02).
      Integer hasSysConfig = db.queryForObject(
          "SELECT count(*) FROM information_schema.tables"
              + " WHERE table_schema='sys' AND table_name='sys_config'",
          Integer.class);
      if (hasSysConfig == null || hasSysConfig == 0) return null;
      var rows = db.queryForList(
          "SELECT config_key, config_value FROM sys.sys_config"
              + " WHERE scope_kind IN ('GLOBAL','LEGACY')"
              + "   AND config_key IN ('security.pwdMinLen','security.pwdComplex','security.loginFailLock','session.timeout','session.single')");
      if (rows.isEmpty()) return null;
      Map<String, String> out = new LinkedHashMap<>();
      for (var r : rows) {
        out.put(String.valueOf(r.get("config_key")), String.valueOf(r.get("config_value")));
      }
      return out;
    } catch (Exception ignored) {
      return null;
    }
  }

  /** 按当前 SYS 安全策略校验口令长度与复杂度。 */
  public void validatePassword(String rawPassword) {
    Policy p = current();
    if (rawPassword == null || rawPassword.length() < p.pwdMinLen()) {
      throw BizException.badRequest("密码长度不能少于 " + p.pwdMinLen() + " 位（依据系统安全策略）");
    }
    String mode = p.pwdComplex() == null ? "不限制" : p.pwdComplex().trim();
    if ("必须含字母和数字".equals(mode)) {
      boolean hasLetter = rawPassword.chars().anyMatch(Character::isLetter);
      boolean hasDigit = rawPassword.chars().anyMatch(Character::isDigit);
      if (!hasLetter || !hasDigit) {
        throw BizException.badRequest("密码复杂度不符合要求：必须同时包含字母和数字");
      }
    } else if ("必须含大小写字母和数字".equals(mode)) {
      boolean hasUpper = rawPassword.chars().anyMatch(Character::isUpperCase);
      boolean hasLower = rawPassword.chars().anyMatch(Character::isLowerCase);
      boolean hasDigit = rawPassword.chars().anyMatch(Character::isDigit);
      if (!hasUpper || !hasLower || !hasDigit) {
        throw BizException.badRequest("密码复杂度不符合要求：必须同时包含大写字母、小写字母和数字");
      }
    }
  }

  /** 登录前检查账号是否处于失败锁定状态。 */
  public void assertNotLocked(String username) {
    if (username == null || username.isBlank()) return;
    String key = username.trim().toLowerCase(Locale.ROOT);
    FailRecord rec = failTracker.get(key);
    if (rec == null) return;
    Instant now = Instant.now();
    synchronized (rec) {
      if (rec.lockedUntil != null && now.isBefore(rec.lockedUntil)) {
        long remainSec = Math.max(1, Duration.between(now, rec.lockedUntil).getSeconds());
        long remainMin = (remainSec + 59) / 60;
        throw BizException.forbidden("账号连续登录失败次数过多，已临时锁定（约 " + remainMin + " 分钟后自动解锁，或联系管理员解锁）");
      }
      if (rec.lockedUntil != null && !now.isBefore(rec.lockedUntil)) {
        rec.failures = 0;
        rec.firstFailureAt = null;
        rec.lockedUntil = null;
      }
    }
  }

  /** 记录一次登录失败；若触发锁定阈值返回 true。 */
  public boolean recordLoginFailure(String username) {
    Policy p = current();
    if (p.loginFailLock() <= 0 || username == null || username.isBlank()) return false;
    String key = username.trim().toLowerCase(Locale.ROOT);
    Instant now = Instant.now();
    FailRecord rec = failTracker.computeIfAbsent(key, k -> new FailRecord());
    synchronized (rec) {
      if (rec.firstFailureAt == null || Duration.between(rec.firstFailureAt, now).toMinutes() >= Math.max(1, lockMinutes)) {
        rec.failures = 0;
        rec.firstFailureAt = now;
        rec.lockedUntil = null;
      }
      rec.failures++;
      if (rec.failures >= p.loginFailLock()) {
        rec.lockedUntil = now.plus(Duration.ofMinutes(Math.max(1, lockMinutes)));
        return true;
      }
      return false;
    }
  }

  /** 登录成功或管理员解锁时清零失败计数。 */
  public void clearFailures(String username) {
    if (username == null || username.isBlank()) return;
    failTracker.remove(username.trim().toLowerCase(Locale.ROOT));
  }

  public boolean isLocked(String username) {
    if (username == null || username.isBlank()) return false;
    FailRecord rec = failTracker.get(username.trim().toLowerCase(Locale.ROOT));
    if (rec == null) return false;
    synchronized (rec) {
      return rec.lockedUntil != null && Instant.now().isBefore(rec.lockedUntil);
    }
  }

  private static int parseInt(String raw, int fallback, int min, int max) {
    if (raw == null || raw.isBlank()) return fallback;
    try {
      int v = Integer.parseInt(raw.trim());
      return Math.max(min, Math.min(max, v));
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private static boolean parseBool(String raw, boolean fallback) {
    if (raw == null || raw.isBlank()) return fallback;
    if ("true".equalsIgnoreCase(raw.trim())) return true;
    if ("false".equalsIgnoreCase(raw.trim())) return false;
    return fallback;
  }
}
