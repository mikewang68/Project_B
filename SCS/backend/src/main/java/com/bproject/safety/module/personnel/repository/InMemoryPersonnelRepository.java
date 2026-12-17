package com.bproject.safety.module.personnel.repository;

import com.bproject.safety.module.personnel.model.BraceletStatuses;
import com.bproject.safety.module.personnel.model.DemoPersonnel;
import com.bproject.safety.module.personnel.model.PersonRiskLevels;
import com.bproject.safety.module.personnel.model.PersonStatuses;
import com.bproject.safety.support.demo.DemoResettableStore;
import com.bproject.safety.support.siteplan.SitePlan;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/**
 * 内存人员台账：7 名 Demo 人员。坐标取站场窗口里的命名锚点（{@link com.bproject.safety.support.siteplan.SitePlan}），
 * 每个人落在自己所属区域的真实轮廓内。
 *
 * <p>Phase B：copy-on-read / copy-on-write——find/save 均经过 {@link DemoPersonnel#copy()}，
 * 修改 find 返回的对象但不调用 save 不会影响仓储内部状态（activeAlertIds 请求级投影同理）。</p>
 */
@Repository
@Profile("!server")
public class InMemoryPersonnelRepository implements PersonnelRepository, DemoResettableStore {

    private final ConcurrentHashMap<String, DemoPersonnel> store = new ConcurrentHashMap<>();

    public InMemoryPersonnelRepository() {
        // 不在构造器隐式灌种；由 DemoSeedInitializer 在 app.demo.seed-enabled=true 时统一初始化。
    }

    /** 重新灌入种子（DemoResettableStore，仅 Demo 种子初始化器 / 测试调用）。 */
    @Override
    public void resetDemoData() {
        store.clear();
        seed().forEach(p -> store.put(p.id, p.snapshotBaseline().copy()));
    }

    private static List<DemoPersonnel> seed() {
        return java.util.List.of(
                person("P-ZHAO", "P-24018", "赵磊", "装卸一班", "装卸区 A", "WB-018", 78,
                        "在线", "在线", "优秀", "正常", "normal", "warehouse-bay-03", 5.8, 0, "刚刚"),
                person("P-002", "P-23007", "李娜", "安全管理组", "装卸区 A", "WB-007", 91,
                        "在线", "在线", "优秀", "正常", "normal", "warehouse-bay-11", 4.2, 0, "3秒前"),
                person("P-003", "P-22032", "王强", "设备维保班", "翻箱机区", "WB-032", 56,
                        "在线", "在线", "较低", "关注", "warning", "tipper-unit-02", 6.1, 1, "12秒前"),
                person("P-004", "V-10012", "陈晨", "外协单位", "装卸区 B", "WB-112", 84,
                        "在线", "在线", "良好", "高风险", "danger", "silo-cement", 3.7, 2, "5秒前"),
                person("P-005", "P-24021", "孙磊", "装卸二班", "车辆通道", "WB-021", 16,
                        "在线", "低电量", "良好", "关注", "warning", "main-road-silo", 7.3, 1, "7秒前"),
                person("P-006", "P-21015", "周静", "质量管理", "装卸区 B", "WB-015", 73,
                        "在线", "在线", "优秀", "正常", "normal", "silo-fly-ash", 2.9, 0, "4秒前"),
                person("P-007", "P-23026", "吴昊", "设备维保班", "龙门吊作业区", "WB-026", 0,
                        "离线", "离线", "无信号", "关注", "offline", "apron-bay-05", 1.8, 1, "18分钟前"));
    }

    private static DemoPersonnel person(String id, String jobNo, String name, String team, String area,
                                        String band, int battery, String status, String bandStatus,
                                        String quality, String risk, String state, String anchor,
                                        double distance, int alerts, String updated) {
        DemoPersonnel p = new DemoPersonnel();
        p.id = id;
        p.jobNo = jobNo;
        p.name = name;
        p.team = team;
        p.area = area;
        p.braceletId = band;
        p.battery = battery;
        // 种子中文状态仅用于装配，落模型统一转机器 code（Demo 种子一次性转换）。
        p.statusCode = PersonStatuses.fromLabel(status);
        p.braceletStatusCode = BraceletStatuses.fromLabel(bandStatus);
        p.positioningQuality = quality;
        p.riskCode = PersonRiskLevels.fromLabel(risk);
        p.state = state;
        double[] spot = SitePlan.get().anchorXY(anchor);
        p.x = spot[0];
        p.y = spot[1];
        p.coordinate = "UWB / " + spot[0] + ", " + spot[1];
        p.distanceToday = distance;
        p.alertsToday = alerts;
        p.lastUpdated = updated;
        return p;
    }

    @Override
    public List<DemoPersonnel> findAll() {
        return store.values().stream()
                .filter(p -> !p.isDeleted)
                .map(DemoPersonnel::copy)
                .sorted(Comparator.comparing(p -> p.id)).toList();
    }

    @Override
    public Optional<DemoPersonnel> findById(String id) {
        DemoPersonnel p = store.get(id);
        return (p == null || p.isDeleted) ? Optional.empty() : Optional.of(p.copy());
    }

    @Override
    public DemoPersonnel save(DemoPersonnel person) {
        DemoPersonnel persisted = person.copy();
        store.put(person.id, persisted);
        return persisted.copy();
    }
}
