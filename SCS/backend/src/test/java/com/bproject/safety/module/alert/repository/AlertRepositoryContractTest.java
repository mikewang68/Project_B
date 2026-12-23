package com.bproject.safety.module.alert.repository;

import com.bproject.safety.module.alert.model.AlertEvidence;
import com.bproject.safety.module.alert.model.AlertPageResult;
import com.bproject.safety.module.alert.model.AlertStatuses;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.model.RiskLevels;
import com.bproject.safety.module.alert.seed.AlertDemoSeeder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Step 2: AlertRepository 契约一致性测试 (InMemory 基线)")
class AlertRepositoryContractTest {

    private AlertRepository repository;
    private Clock clock;

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(Instant.parse("2026-09-22T12:00:00Z"), ZoneId.of("Asia/Shanghai"));
        repository = new InMemoryAlertRepository(clock);
        List<DemoAlert> seeds = AlertDemoSeeder.buildSeeds(clock);
        seeds.forEach(repository::save);
    }

    @Test
    @DisplayName("findAll / count 契约")
    void testFindAllAndCount() {
        assertThat(repository.count()).isEqualTo(12);
        List<DemoAlert> all = repository.findAll();
        assertThat(all).hasSize(12);
    }

    @Test
    @DisplayName("findById 契约")
    void testFindById() {
        Optional<DemoAlert> opt = repository.findById("ALM-20260904-001");
        assertThat(opt).isPresent();
        assertThat(opt.get().title).isEqualTo("人员进入龙门吊作业区域");
        assertThat(opt.get().timeline).isNotEmpty();
        assertThat(opt.get().evidence).isNotNull();
    }

    @Test
    @DisplayName("findOpenByDedupKey: 找到未关闭告警，忽略已关闭告警")
    void testFindOpenByDedupKey() {
        DemoAlert alert = new DemoAlert();
        alert.id = "ALM-DEDUP-001";
        alert.dedupKey = "COLLISION:DEV-01:DEV-02";
        alert.statusCode = AlertStatuses.PROCESSING;
        repository.save(alert);

        Optional<DemoAlert> found = repository.findOpenByDedupKey("COLLISION:DEV-01:DEV-02");
        assertThat(found).isPresent();
        assertThat(found.get().id).isEqualTo("ALM-DEDUP-001");

        // 关闭告警
        alert.statusCode = AlertStatuses.CLOSED;
        repository.save(alert);

        Optional<DemoAlert> foundAfterClose = repository.findOpenByDedupKey("COLLISION:DEV-01:DEV-02");
        assertThat(foundAfterClose).isEmpty();
    }

    @Test
    @DisplayName("filter & page 契约")
    void testFilterAndPage() {
        AlertQuery q = AlertQuery.of(null, "紧急", null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        AlertPageResult page = repository.page(q);
        assertThat(page.list()).allMatch(a -> RiskLevels.URGENT.equals(a.riskCode));
        assertThat(page.page()).isEqualTo(1);
        assertThat(page.pageSize()).isEqualTo(10);
    }

    @Test
    @DisplayName("摄像头编号精确匹配 AI 证据，保留人员作为告警对象")
    void matchesAiEvidenceCamera() {
        DemoAlert alert = repository.findById("ALM-20260904-001").orElseThrow();
        alert.target = "作业人员 P-1042";
        alert.evidence = AlertEvidence.AiEvidence.of("helmet", List.of(), 95, "PPE", "CAM-099", "12:00");
        repository.save(alert);
        AlertQuery camera = AlertQuery.of("cam-099", null, null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        AlertQuery other = AlertQuery.of("CAM-09", null, null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        assertThat(repository.page(camera).list()).extracting(a -> a.target).containsExactly("作业人员 P-1042");
        assertThat(repository.page(other).list()).extracting(a -> a.id).doesNotContain(alert.id);
    }

    @Test
    @DisplayName("keyword 契约：设备/人员历史告警可按去重键中的主键检索")
    void testKeywordMatchesDedupKeyParticipant() {
        DemoAlert alert = new DemoAlert();
        alert.id = "ALM-DEDUP-002";
        alert.title = "转运车辆 07距离翻箱机 02过近";
        alert.target = "转运车辆 07 / 翻箱机 02";
        alert.dedupKey = "COLLISION:VEH-07:TIP-02";
        alert.statusCode = AlertStatuses.PENDING_CONFIRM;
        repository.save(alert);

        AlertQuery byVehicle = AlertQuery.of("VEH-07", null, null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        AlertQuery byTipper = AlertQuery.of("TIP-02", null, null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        AlertQuery unrelated = AlertQuery.of("VEH-08", null, null, null, null, null, null, null, null, null, null, null, null, 1, 10);
        assertThat(repository.page(byVehicle).list()).extracting(a -> a.id).contains("ALM-DEDUP-002");
        assertThat(repository.page(byTipper).list()).extracting(a -> a.id).contains("ALM-DEDUP-002");
        assertThat(repository.page(unrelated).list()).extracting(a -> a.id).doesNotContain("ALM-DEDUP-002");
    }
}
