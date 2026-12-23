package com.bproject.safety.support.siteplan;

import com.bproject.safety.common.geo.Polygon2D;
import com.bproject.safety.module.fence.model.FencePoint;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/**
 * 站场窗口：首页底图百分比坐标对应的 CAD-ZSB 米制范围。
 *
 * <p>页面上的围栏、人员、设备位置都是"底图百分比 0~100"。这里规定这块百分比对应图纸上的哪块矩形，
 * 由 {@code tools/cad/build_site_plan.py} 从 {@code 给大连大.dwg} 生成，产物在
 * {@code db/siteplan/<坐标版本>.plan.json}。网关把米制位置换算成百分比后再上报：</p>
 * <pre>x% = (x_m - x_min) / width * 100        y% = (y_max - y_m) / height * 100（屏幕上方为北）</pre>
 *
 * <p>8 大分区的轮廓也在这里。旧版的"装卸区 A/B"那套区域名还在字典、告警、分析里用，
 * 所以区域判定仍返回旧名称，只是位置换成了真实分区。</p>
 */
public final class SitePlan {
    public static final String VERSION = "CAD-ZSB-V1.1";
    private static final SitePlan INSTANCE = load();

    /** 窗口的米制范围（CAD-ZSB 局部坐标）。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Window(double xMin, double xMax, double yMin, double yMax) {
        public double width() {
            return xMax - xMin;
        }

        public double height() {
            return yMax - yMin;
        }
    }

    /** 一个监控分区。legacyCode / legacyName 为空表示这个分区没有对应的旧区域名，人员落在这里归入兜底区域。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Area(String code, String name, String legacyCode, String legacyName, List<double[][]> partsPct) {
    }

    /** 坐标包里的围栏，顶点已换算成百分比，作为围栏模块的演示数据。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Fence(String id, String name, String zoneCode, String areaCode, String area, String kind,
                        String tone, String riskLevel, List<double[]> polygonPct, Double bufferDistanceM,
                        Double heightM) {
        public List<FencePoint> polygon() {
            return polygonPct.stream().map(point -> new FencePoint(point[0], point[1])).toList();
        }
    }

    private static final String RESOURCE = "db/siteplan/" + VERSION + ".plan.json";

    /** 站场窗口文件的字段是下划线命名，这里按同样的规则读取。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    private record Plan(String coordinateVersion, Window window, Map<String, String> fallbackArea,
                        List<String> legacyAreaOrder, List<Area> areas, List<Fence> fences,
                        Map<String, List<Double>> anchorsPct) {
    }

    private final Plan plan;

    private SitePlan(Plan plan) {
        if (!VERSION.equals(plan.coordinateVersion())) {
            throw new IllegalStateException("站场窗口的坐标版本是 " + plan.coordinateVersion() + "，与代码里的 " + VERSION + " 不一致");
        }
        Window window = plan.window();
        if (window.width() <= 0 || window.height() <= 0 || plan.areas().isEmpty()) {
            throw new IllegalStateException("站场窗口文件不完整：" + RESOURCE);
        }
        for (Area area : plan.areas()) {
            if (area.legacyName() != null && !plan.legacyAreaOrder().contains(area.legacyName())) {
                throw new IllegalStateException("分区 " + area.code() + " 的旧区域名 " + area.legacyName() + " 不在 legacy_area_order 里");
            }
        }
        this.plan = plan;
    }

    private static SitePlan load() {
        ObjectMapper mapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        try (InputStream input = new ClassPathResource(RESOURCE).getInputStream()) {
            return new SitePlan(mapper.readValue(input, Plan.class));
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("读取站场窗口 " + RESOURCE + " 失败，请先运行 SCS/tools/cad/build_site_plan.py", ex);
        }
    }

    public static SitePlan get() {
        return INSTANCE;
    }

    public String coordinateVersion() {
        return plan.coordinateVersion();
    }

    public Window window() {
        return plan.window();
    }

    /** 百分比坐标 → 站场米制局部坐标。 */
    public double[] toMetres(double xPct, double yPct) {
        Window window = plan.window();
        return new double[]{window.xMin() + xPct / 100.0 * window.width(),
                window.yMax() - yPct / 100.0 * window.height()};
    }

    /** 站场米制局部坐标 → 百分比坐标。 */
    public double[] toPercent(double xM, double yM) {
        Window window = plan.window();
        return new double[]{(xM - window.xMin()) / window.width() * 100.0,
                (window.yMax() - yM) / window.height() * 100.0};
    }

    /** 旧版区域名，按改造前的顺序列出，最后是兜底的"车辆通道"。 */
    public List<String> legacyAreaNames() {
        return plan.legacyAreaOrder();
    }

    /** 按百分比坐标解析所属固定作业区的旧版区域名；不在任何分区里时返回兜底区域。 */
    public String legacyAreaOf(double xPct, double yPct) {
        for (Area area : plan.areas()) {
            for (double[][] part : area.partsPct()) {
                if (Polygon2D.contains(xPct, yPct, List.of(part))) {
                    return area.legacyName() != null ? area.legacyName() : fallbackName();
                }
            }
        }
        return fallbackName();
    }

    public List<Fence> fences() {
        return plan.fences();
    }

    /** 命名锚点（百分比坐标），给演示人员和设备落位用。名称不存在时直接报错，避免演示数据悄悄落到左上角。 */
    public FencePoint anchor(String name) {
        List<Double> point = plan.anchorsPct().get(name);
        if (point == null || point.size() != 2) {
            throw new IllegalArgumentException("站场窗口里没有锚点：" + name);
        }
        return new FencePoint(point.get(0), point.get(1));
    }

    /** 锚点的百分比坐标 {x, y}。 */
    public double[] anchorXY(String name) {
        return anchor(name).xy();
    }

    private String fallbackName() {
        return plan.fallbackArea().get("legacy_name");
    }
}
