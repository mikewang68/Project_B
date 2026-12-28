package com.bproject.safety.infrastructure.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

@DisplayName("存量主键序列解析、PK 冲突识别与非 PG 透传单元测试")
class LegacySequenceSynchronizerTest {

    @Test
    @DisplayName("parseSequenceFromDefault：准确识别带/不带 schema 与双引号的 nextval 默认值，拒绝非法标识符")
    void parsesColumnDefaultSequencesSafely() {
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(
                "nextval('safety_legacy.seq_safety_alert_linkage_step'::regclass)", "safety_legacy"))
                .isEqualTo("safety_legacy.seq_safety_alert_linkage_step");
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(
                "nextval('\"safety_legacy\".\"seq_safety_alert_linkage_step\"'::regclass)", "safety_legacy"))
                .isEqualTo("safety_legacy.seq_safety_alert_linkage_step");
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(
                "nextval('seq_safety_alert_linkage_step'::regclass)", "safety_legacy"))
                .isEqualTo("safety_legacy.seq_safety_alert_linkage_step");
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(
                "nextval('safety.seq_ops_event_log')", "safety"))
                .isEqualTo("safety.seq_ops_event_log");
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault("1000", "safety_legacy")).isNull();
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(null, "safety_legacy")).isNull();
        assertThat(LegacySequenceSynchronizer.parseSequenceFromDefault(
                "nextval('safety_legacy.bad;drop_table'::regclass)", "safety_legacy")).isNull();
    }

    @Test
    @DisplayName("isPrimaryKeyIdCollision：精准命中 pk_safety_alert_linkage_step 与 Key (id)=，放过业务唯一键冲突")
    void identifiesPrimaryKeyCollisionsWithoutSwallowingBusinessUniques() {
        DuplicateKeyException prodErr = new DuplicateKeyException(
                "PreparedStatementCallback; SQL [INSERT INTO safety_legacy.safety_alert_linkage_step (...)]; "
                        + "ERROR: duplicate key value violates unique constraint \"pk_safety_alert_linkage_step\"\n"
                        + "  Detail: Key (id)=(1012) already exists.");
        assertThat(LegacySequenceSynchronizer.isPrimaryKeyIdCollision(prodErr, "pk_safety_alert_linkage_step"))
                .isTrue();

        DuplicateKeyException nestedCause = new DuplicateKeyException("wrapper",
                new RuntimeException("ERROR: duplicate key value violates unique constraint \"pk_safety_alert_timeline\""));
        assertThat(LegacySequenceSynchronizer.isPrimaryKeyIdCollision(nestedCause, "pk_safety_alert_timeline"))
                .isTrue();

        // 业务唯一键冲突绝对不能被误判为主键序列冲突
        DuplicateKeyException bizUniqueStep = new DuplicateKeyException(
                "ERROR: duplicate key value violates unique constraint \"uq_safety_alert_linkage_step_no\"\n"
                        + "  Detail: Key (linkage_id, step_no)=(1005, 1) already exists.");
        assertThat(LegacySequenceSynchronizer.isPrimaryKeyIdCollision(bizUniqueStep, "pk_safety_alert_linkage_step"))
                .isFalse();

        DuplicateKeyException bizUniqueAlertNo = new DuplicateKeyException(
                "ERROR: duplicate key value violates unique constraint \"uq_safety_alert_no\"\n"
                        + "  Detail: Key (alert_no)=(ALM-20261228-001) already exists.");
        assertThat(LegacySequenceSynchronizer.isPrimaryKeyIdCollision(bizUniqueAlertNo, "pk_safety_alert_linkage_step"))
                .isFalse();
    }

    @Test
    @DisplayName("非 PG/openGauss 环境下 executeWithSequenceSelfHeal 零开销直通")
    void nonPostgresPassesThroughDirectly() {
        AtomicInteger calls = new AtomicInteger();
        String result = LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                null, false, "safety_alert_linkage_step", "pk_safety_alert_linkage_step",
                "seq_safety_alert_linkage_step", () -> {
                    calls.incrementAndGet();
                    return "ok";
                });
        assertThat(result).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(1);

        assertThatThrownBy(() -> LegacySequenceSynchronizer.executeWithSequenceSelfHeal(
                null, false, "safety_alert_linkage_step", "pk_safety_alert_linkage_step",
                "seq_safety_alert_linkage_step", () -> {
                    throw new DuplicateKeyException("pk_safety_alert_linkage_step");
                })).isInstanceOf(DuplicateKeyException.class);
    }
}
