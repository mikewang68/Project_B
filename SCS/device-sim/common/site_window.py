"""站场窗口：SCS 首页底图百分比坐标对应的 CAD-ZSB 米制范围。

由 SCS/tools/cad/build_site_plan.py 生成，不要手改。权威值在
SCS/backend/src/main/resources/db/siteplan/CAD-ZSB-V1.1.plan.json。
模拟器把米制位置换成百分比再上报：
    x_pct = (x_m - X_MIN) / WIDTH * 100
    y_pct = (Y_MAX - y_m) / HEIGHT * 100        # 屏幕上方为北
"""
COORDINATE_VERSION = "CAD-ZSB-V1.1"
X_MIN, X_MAX = 3300.0, 4630.0
Y_MIN, Y_MAX = 1470.0, 1890.0
WIDTH, HEIGHT = X_MAX - X_MIN, Y_MAX - Y_MIN


def to_percent(x_m, y_m):
    """米制局部坐标（CAD-ZSB）→ 底图百分比。"""
    return (x_m - X_MIN) / WIDTH * 100.0, (Y_MAX - y_m) / HEIGHT * 100.0
