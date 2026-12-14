package com.bdemo.iam.v22;

import com.bdemo.iam.common.BizException;
import com.bdemo.iam.config.AppProperties;
import com.bdemo.iam.log.RequestTimingFilter;
import com.bdemo.iam.navigation.service.NavigationMenuWriteService;
import com.bdemo.iam.security.SecurityPolicyService;
import com.bdemo.iam.sso.SsoServiceIdentity;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V22 核心增量能力单元测试（无数据库依赖）：
 * 覆盖等保口令复杂度/失败锁定策略、代码级耗时埋点过滤器、动态菜单入口模式规范化与服务令牌受众识别。
 */
class IamV22FeatureTest {

  @Test
  void passwordPolicyEnforcesMinLenAndComplexity() {
    SecurityPolicyService svc = new SecurityPolicyService();
    ReflectionTestUtils.setField(svc, "defaultMinLen", 8);
    ReflectionTestUtils.setField(svc, "defaultComplex", "必须含大小写字母和数字");
    svc.invalidateCache();

    // 长度不足拒绝
    assertThatThrownBy(() -> svc.validatePassword("Ab12345"))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("8");

    // 缺少大写拒绝
    assertThatThrownBy(() -> svc.validatePassword("abcdef12"))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("大写");

    // 缺少数字拒绝
    assertThatThrownBy(() -> svc.validatePassword("Abcdefgh"))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("数字");

    // 合规口令通过
    svc.validatePassword("Abcdef12");
  }

  @Test
  void loginFailureLockoutAndAdminUnlockLifecycle() {
    SecurityPolicyService svc = new SecurityPolicyService();
    ReflectionTestUtils.setField(svc, "defaultFailLock", 3);
    ReflectionTestUtils.setField(svc, "lockMinutes", 15);
    svc.invalidateCache();

    assertThat(svc.isLocked("lock_tester")).isFalse();
    assertThat(svc.recordLoginFailure("lock_tester")).isFalse();
    assertThat(svc.recordLoginFailure("lock_tester")).isFalse();
    assertThat(svc.recordLoginFailure("lock_tester")).isTrue();
    assertThat(svc.isLocked("lock_tester")).isTrue();

    assertThatThrownBy(() -> svc.assertNotLocked("lock_tester"))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("锁定");

    // 管理员解锁后恢复可登录
    svc.clearFailures("lock_tester");
    assertThat(svc.isLocked("lock_tester")).isFalse();
    svc.assertNotLocked("lock_tester");
  }

  @Test
  void requestTimingFilterStampsHeaderAndProvidesDurationMs() throws Exception {
    RequestTimingFilter filter = new RequestTimingFilter();
    MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/iam/auth/me");
    MockHttpServletResponse res = new MockHttpServletResponse();
    AtomicReference<Integer> capturedInside = new AtomicReference<>();

    FilterChain chain = (request, response) -> {
      try {
        Thread.sleep(5);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      capturedInside.set(RequestTimingFilter.currentDurationMs());
      response.getWriter().write("{\"code\":0}");
    };

    filter.doFilter(req, res, chain);

    assertThat(capturedInside.get()).isNotNull().isGreaterThanOrEqualTo(0);
    assertThat(res.getHeader("X-Exec-Time-Ms")).isNotBlank();
    assertThat(Double.parseDouble(res.getHeader("X-Exec-Time-Ms"))).isGreaterThanOrEqualTo(0.0);
    assertThat(res.getHeader("X-Server-Timestamp")).isNotBlank();
    // 请求结束后 ThreadLocal 必须清理，防止线程复用污染
    assertThat(RequestTimingFilter.currentDurationMs()).isNull();
  }

  @Test
  void normalizeEntryModeSupportsExternalRouteAndLegacyTabTarget() {
    assertThat(NavigationMenuWriteService.normalizeEntryMode("DIRECTORY", "SPA_ROUTE")).isEqualTo("NONE");
    assertThat(NavigationMenuWriteService.normalizeEntryMode("PAGE", null)).isEqualTo("SPA_ROUTE");
    assertThat(NavigationMenuWriteService.normalizeEntryMode("PAGE", "TAB_TARGET")).isEqualTo("TAB");
    assertThat(NavigationMenuWriteService.normalizeEntryMode("PAGE", "external_route")).isEqualTo("EXTERNAL_ROUTE");
    assertThatThrownBy(() -> NavigationMenuWriteService.normalizeEntryMode("PAGE", "INVALID_MODE"))
        .isInstanceOf(BizException.class);
  }

  @Test
  void ssoServiceIdentityMatchesAudienceInConstantTime() {
    AppProperties props = new AppProperties();
    props.getSso().setServiceTokens("psms=123456789012345678901234psms,sys=123456789012345678901234sysx");
    SsoServiceIdentity identity = new SsoServiceIdentity(props);

    assertThat(identity.matchAudience("123456789012345678901234psms")).isEqualTo("psms");
    assertThat(identity.matchAudience("123456789012345678901234sysx")).isEqualTo("sys");
    assertThat(identity.matchAudience("wrong-token-value-1234567890")).isNull();
    assertThat(identity.matchAudience("")).isNull();
  }
}
