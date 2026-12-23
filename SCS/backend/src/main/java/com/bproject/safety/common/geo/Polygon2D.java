package com.bproject.safety.common.geo;

import com.bproject.safety.module.fence.model.FencePoint;
import com.bproject.safety.support.siteplan.SitePlan;
import java.util.ArrayList;
import java.util.List;

/**
 * 二维百分比坐标几何工具：用于电子围栏 Point-In-Polygon 判定与外围逻辑缓冲区计算。
 *
 * <p>百分比坐标的横纵比例不同（站场窗口不是正方形），凡是涉及"距离"的计算都先换到站场米制坐标
 * （{@link SitePlan}）再算。缓冲距离、点到围栏的距离，单位都是米。</p>
 */
public final class Polygon2D {

    private Polygon2D() {
    }

    /** 带镂空内环的包含判定：在外环内部且不在任何镂空内环内部。 */
    public static boolean contains(double px, double py, List<FencePoint> outer, List<List<FencePoint>> holes) {
        if (outer == null || outer.size() < 3) {
            return false;
        }
        List<double[]> outerCoords = outer.stream().map(FencePoint::xy).toList();
        if (!contains(px, py, outerCoords)) {
            return false;
        }
        if (holes != null) {
            for (List<FencePoint> hole : holes) {
                if (hole != null && hole.size() >= 3) {
                    List<double[]> holeCoords = hole.stream().map(FencePoint::xy).toList();
                    if (contains(px, py, holeCoords)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** 点是否在多边形内部（射线法，边界点按内部处理）。coords 为按顺序排列的顶点。 */
    public static boolean contains(double px, double py, List<double[]> coords) {
        if (coords == null || coords.size() < 3) {
            return false;
        }
        boolean inside = false;
        int n = coords.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = coords.get(i)[0];
            double yi = coords.get(i)[1];
            double xj = coords.get(j)[0];
            double yj = coords.get(j)[1];
            boolean intersect = ((yi > py) != (yj > py))
                    && (px < (xj - xi) * (py - yi) / ((yj - yi) == 0 ? 1e-9 : (yj - yi)) + xi);
            if (intersect) {
                inside = !inside;
            }
            // 点落在边线上视为内部
            if (onSegment(px, py, xi, yi, xj, yj)) {
                return true;
            }
        }
        return inside;
    }

    private static boolean onSegment(double px, double py, double x1, double y1, double x2, double y2) {
        double cross = (px - x1) * (y2 - y1) - (py - y1) * (x2 - x1);
        if (Math.abs(cross) > 1e-6) {
            return false;
        }
        return px >= Math.min(x1, x2) - 1e-6 && px <= Math.max(x1, x2) + 1e-6
                && py >= Math.min(y1, y2) - 1e-6 && py <= Math.max(y1, y2) + 1e-6;
    }

    /** 外扩时斜接长度超过缓冲距离的这个倍数就改成倒角，避免尖角处拉出长刺。 */
    private static final double MITER_LIMIT = 4.0;
    private static final double EPSILON_M = 0.001;

    /**
     * 将多边形按缓冲距离（米）向外扩展，生成外围逻辑缓冲区（隔离带）多边形。
     *
     * <p>在站场米制坐标里把每条边向外平移缓冲距离，取相邻两条偏移边的交点作为新顶点，
     * 尖角处斜接过长时改用倒角；结果换回百分比并钳位到 [0, 100]。
     * 凹多边形在宽度不足两倍缓冲距离的窄处可能自交，这个多边形只用于展示，
     * "是否进入隔离带"用 {@link #isInBufferZone} 按距离判定。</p>
     */
    public static List<FencePoint> expandPolygon(List<FencePoint> polygon, double bufferDistance) {
        if (polygon == null || polygon.isEmpty()) {
            return new ArrayList<>();
        }
        if (polygon.size() < 3 || bufferDistance <= 0) {
            return new ArrayList<>(polygon);
        }
        SitePlan plan = SitePlan.get();
        List<double[]> ring = new ArrayList<>();
        for (FencePoint point : polygon) {
            double[] metre = plan.toMetres(point.x(), point.y());
            if (ring.isEmpty() || Math.hypot(metre[0] - ring.get(ring.size() - 1)[0],
                    metre[1] - ring.get(ring.size() - 1)[1]) > EPSILON_M) {
                ring.add(metre);
            }
        }
        int n = ring.size();
        if (n > 1 && Math.hypot(ring.get(0)[0] - ring.get(n - 1)[0], ring.get(0)[1] - ring.get(n - 1)[1]) <= EPSILON_M) {
            n--; // 首尾重复的闭合点
        }
        if (n < 3) {
            return new ArrayList<>(polygon);
        }
        double twiceArea = 0;
        for (int i = 0; i < n; i++) {
            double[] a = ring.get(i), b = ring.get((i + 1) % n);
            twiceArea += a[0] * b[1] - b[0] * a[1];
        }
        // 逆时针（y 向上）时，多边形的外侧在有向边的右边
        double side = twiceArea > 0 ? 1 : -1;
        double[][] directions = new double[n][];
        double[][] normals = new double[n][];
        for (int i = 0; i < n; i++) {
            double[] a = ring.get(i), b = ring.get((i + 1) % n);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            directions[i] = new double[]{(b[0] - a[0]) / length, (b[1] - a[1]) / length};
            normals[i] = new double[]{side * directions[i][1], -side * directions[i][0]};
        }
        List<double[]> expanded = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int incoming = (i + n - 1) % n, outgoing = i;
            double[] vertex = ring.get(i);
            double[] onIncoming = {vertex[0] + normals[incoming][0] * bufferDistance,
                    vertex[1] + normals[incoming][1] * bufferDistance};
            double[] onOutgoing = {vertex[0] + normals[outgoing][0] * bufferDistance,
                    vertex[1] + normals[outgoing][1] * bufferDistance};
            double[] u = directions[incoming], v = directions[outgoing];
            double denominator = u[0] * v[1] - u[1] * v[0];
            if (Math.abs(denominator) <= 1e-9) {
                expanded.add(onOutgoing); // 前后两条边共线
                continue;
            }
            double along = ((onOutgoing[0] - onIncoming[0]) * v[1]
                    - (onOutgoing[1] - onIncoming[1]) * v[0]) / denominator;
            double[] mitred = {onIncoming[0] + along * u[0], onIncoming[1] + along * u[1]};
            if (Math.hypot(mitred[0] - vertex[0], mitred[1] - vertex[1]) <= MITER_LIMIT * bufferDistance) {
                expanded.add(mitred);
            } else {
                expanded.add(onIncoming);
                expanded.add(onOutgoing);
            }
        }
        List<FencePoint> result = new ArrayList<>(expanded.size());
        for (double[] metre : expanded) {
            double[] pct = plan.toPercent(metre[0], metre[1]);
            result.add(new FencePoint(precise(clamp(pct[0], 0.0, 100.0)), precise(clamp(pct[1], 0.0, 100.0))));
        }
        return result;
    }

    /**
     * 计算点到多边形各边轮廓的最短距离（米）。
     */
    public static double distanceToPolygon(double px, double py, List<FencePoint> polygon) {
        if (polygon == null || polygon.size() < 2) {
            return Double.MAX_VALUE;
        }
        SitePlan plan = SitePlan.get();
        double[] point = plan.toMetres(px, py);
        double minDistance = Double.MAX_VALUE;
        int n = polygon.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double[] p1 = plan.toMetres(polygon.get(j).x(), polygon.get(j).y());
            double[] p2 = plan.toMetres(polygon.get(i).x(), polygon.get(i).y());
            double dist = pointToSegmentDistance(point[0], point[1], p1[0], p1[1], p2[0], p2[1]);
            if (dist < minDistance) {
                minDistance = dist;
            }
        }
        return round(minDistance);
    }

    private static double pointToSegmentDistance(double px, double py, double x1, double y1, double x2, double y2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double l2 = dx * dx + dy * dy;
        if (l2 < 1e-8) {
            return Math.sqrt((px - x1) * (px - x1) + (py - y1) * (py - y1));
        }
        double t = Math.max(0.0, Math.min(1.0, ((px - x1) * dx + (py - y1) * dy) / l2));
        double projX = x1 + t * dx;
        double projY = y1 + t * dy;
        return Math.sqrt((px - projX) * (px - projX) + (py - projY) * (py - projY));
    }

    /**
     * 判断是否在围栏外围逻辑缓冲区（隔离带）：不在内部且到围栏轮廓的距离（米）<= bufferDistance。
     */
    public static boolean isInBufferZone(double px, double py, List<FencePoint> polygon, double bufferDistance) {
        if (polygon == null || polygon.size() < 3 || bufferDistance <= 0) {
            return false;
        }
        List<double[]> coords = polygon.stream().map(FencePoint::xy).toList();
        if (contains(px, py, coords)) {
            return false; // 已在物理红线内部
        }
        return distanceToPolygon(px, py, polygon) <= bufferDistance;
    }

    /**
     * 在外围逻辑缓冲区（隔离带）内选取一个模拟靠近点：从第一个顶点沿远离质心的方向外移半个缓冲距离（米）。
     */
    public static FencePoint bufferApproachPoint(List<FencePoint> polygon, double bufferDistance) {
        if (polygon == null || polygon.size() < 3) {
            return new FencePoint(50.0, 50.0);
        }
        SitePlan plan = SitePlan.get();
        double sumX = 0, sumY = 0;
        double[][] ring = new double[polygon.size()][];
        for (int i = 0; i < polygon.size(); i++) {
            ring[i] = plan.toMetres(polygon.get(i).x(), polygon.get(i).y());
            sumX += ring[i][0];
            sumY += ring[i][1];
        }
        double[] p0 = ring[0];
        double dx = p0[0] - sumX / ring.length;
        double dy = p0[1] - sumY / ring.length;
        double len = Math.hypot(dx, dy);
        double offset = bufferDistance * 0.5;
        double ax = len > 1e-4 ? p0[0] + (dx / len) * offset : p0[0] + offset;
        double ay = len > 1e-4 ? p0[1] + (dy / len) * offset : p0[1] + offset;
        double[] pct = plan.toPercent(ax, ay);
        return new FencePoint(round(clamp(pct[0], 0.0, 100.0)), round(clamp(pct[1], 0.0, 100.0)));
    }

    private static double clamp(double val, double min, double max) {
        return Math.max(min, Math.min(max, val));
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double precise(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}

