package com.bdemo.iam.sso;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 锁定 SSO 注销端点配置的兼容解析：
 * 1) 契约标准写法（分号 + 小写）；
 * 2) 线上环境变量实际写法（逗号 + 大写 SYS=/WMS=），修复前会被解析成单个粘连键导致注销通知全部失败。
 */
@DisplayName("SLO 注销端点解析兼容性")
class SsoLogoutEndpointsCompatTest {

  @Test
  @DisplayName("线上逗号分隔与大写受众键可正确拆分为小写受众条目")
  void parsesCommaSeparatedUppercaseEntries() {
    Map<String, String> m = SsoLogoutNotifier.parseEndpoints(
        "SYS=http://sys.bpoc-cloud.svc.cluster.local:20982/api/v1/sys/auth/sso/revoke,"
            + "WMS=http://wms.bpoc-cloud.svc.cluster.local:18081/api/v1/auth/sso/revoke");
    assertEquals(2, m.size());
    assertEquals("http://sys.bpoc-cloud.svc.cluster.local:20982/api/v1/sys/auth/sso/revoke", m.get("sys"));
    assertEquals("http://wms.bpoc-cloud.svc.cluster.local:18081/api/v1/auth/sso/revoke", m.get("wms"));
  }

  @Test
  @DisplayName("标准分号写法与混合写法保持一致，非法项不污染相邻项")
  void parsesMixedSeparatorsAndSkipsGarbage() {
    Map<String, String> m = SsoLogoutNotifier.parseEndpoints(
        "PSMS=http://psms:20910/api/auth/sso/revoke; scs=http://scs:18082/api/v1/auth/sso/revoke,broken,WMS=ftp://bad");
    assertEquals(2, m.size());
    assertEquals("http://psms:20910/api/auth/sso/revoke", m.get("psms"));
    assertEquals("http://scs:18082/api/v1/auth/sso/revoke", m.get("scs"));
  }

  @Test
  @DisplayName("IAM 通知器使用自身服务身份令牌向目标受众发撤销（与 SSO_PROTOCOL 一致）")
  void serviceTokenResolvedForLowercaseAudience() throws Exception {
    var props = new com.bdemo.iam.config.AppProperties();
    props.getSso().setServiceTokens("psms=" + "p".repeat(40) + ",wms=" + "w".repeat(40));
    SsoServiceIdentity identity = new SsoServiceIdentity(props);
    assertTrue(identity.authorize("psms", "p".repeat(40)));
    assertEquals("p".repeat(40), identity.tokenFor("PSMS"));
  }
}
