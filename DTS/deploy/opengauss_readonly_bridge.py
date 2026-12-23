#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DTS 整合库（openGauss 6.0.6，bpoc_integrated_v10）只读桥接适配器。

背景与边界（严格只监不控）：
1. 整合库采用 openGauss 私有 SASL 认证机制，Python psycopg2 / 标准 PostgreSQL pgjdbc 均无法认证
   （实测报 "Invalid SCRAM client initialization" / "SASL authentication mechanisms are supported"），
   必须使用官方 opengauss-jdbc-6.0.0 驱动（Driver 类名为 org.postgresql.Driver，URL 前缀 jdbc:postgresql://）。
2. 本模块默认关闭（环境变量 DTS_OPENGAUSS_READ_ENABLED=0 时完全不加载、不连接），仅在显式设为 1/true
   且配置了 DTS_OPENGAUSS_JDBC_URL、DTS_OPENGAUSS_JDBC_JAR（驱动 jar 路径）及账号凭据后才启用。
3. 只读账号 bpoc_dts_app 本身无 DELETE 权限（11 张表还有防删除触发器），但本模块在代码层依然强制：
   - 所有 SQL 语句为内部固定白名单模板，仅拼接参数化 ? 绑定；
   - 仅接受 projectId / regionId / sceneCode 等白名单标识（^[A-Za-z0-9_-]{1,64}$）；
   - 子进程只通过标准输入接收结构化查询名与参数，绝不接收外部任意 SQL 字符串。
4. 严格区分 0 与 null，空库如实返回空列表与 count=0，绝不回退或伪造演示数据。
"""
import json
import os
import re
import subprocess
import threading

_IDENT_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")

JAVA_BRIDGE_SOURCE = r"""
import java.io.*;
import java.sql.*;
import java.util.*;

public class DtsReadBridge {
  private static String esc(Object v) {
    if (v == null) return "null";
    String s = String.valueOf(v);
    StringBuilder b = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"': b.append("\\\""); break;
        case '\\': b.append("\\\\"); break;
        case '\n': b.append("\\n"); break;
        case '\r': b.append("\\r"); break;
        case '\t': b.append("\\t"); break;
        default: if (c < 32) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
      }
    }
    return b.append("\"").toString();
  }

  private static String ident(String v) throws Exception {
    if (v == null || !v.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("INVALID_IDENTIFIER");
    return v;
  }

  private static PreparedStatement bind(Connection c, String sql, List<Object> params) throws Exception {
    PreparedStatement ps = c.prepareStatement(sql);
    ps.setQueryTimeout(10);
    for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
    return ps;
  }

  private static String runQuery(Connection c, String op, Map<String, Object> req) throws Exception {
    String pid = req.get("projectId") == null ? "" : ident(String.valueOf(req.get("projectId")));
    String rid = req.get("regionId") == null ? "" : ident(String.valueOf(req.get("regionId")));
    List<Object> p = new ArrayList<>();
    String sql;
    if ("health".equals(op)) {
      sql = "SELECT current_database(), current_user, (SELECT count(*) FROM dts.dts_yard_scene WHERE 1=1";
      if (!pid.isEmpty()) { sql += " AND project_id=?"; p.add(pid); }
      if (!rid.isEmpty()) { sql += " AND region_id=?"; p.add(rid); }
      sql += ") FROM (SELECT 1) t";
    } else if ("scenes".equals(op)) {
      sql = "SELECT id, scene_code, scene_name, yard_display_label, coord_system_code, active_cad_version, active_bundle_version, render_mode, scene_status, project_id, region_id, subsystem_code FROM dts.dts_yard_scene WHERE valid=1 AND subsystem_code='DTS'";
      if (!pid.isEmpty()) { sql += " AND project_id=?"; p.add(pid); }
      if (!rid.isEmpty()) { sql += " AND region_id=?"; p.add(rid); }
      sql += " ORDER BY project_id, region_id, id LIMIT 200";
    } else if ("layers".equals(op)) {
      sql = "SELECT l.id, l.scene_id, l.layer_code, l.layer_name, l.layer_category, l.default_visible, l.toggleable, l.render_priority FROM dts.dts_scene_layer l WHERE l.valid=1 AND EXISTS (SELECT 1 FROM dts.dts_yard_scene s WHERE s.id=l.scene_id AND s.project_id=? AND s.region_id=?) ORDER BY l.render_priority, l.id LIMIT 500";
      p.add(pid); p.add(rid);
    } else if ("assets".equals(op)) {
      sql = "SELECT id, scene_id, layer_id, asset_code, asset_name, asset_category, asset_format, lod_level, current_version_no, placed_x_m, placed_y_m, placed_z_m, valid FROM dts.dts_model_asset WHERE valid=1 AND project_id=? AND region_id=? ORDER BY id LIMIT 500";
      p.add(pid); p.add(rid);
    } else if ("cad".equals(op)) {
      sql = "SELECT id, scene_id, cad_drawing_version, feature_code, feature_name, feature_type, design_x_m, design_y_m, design_z_m, design_azimuth_deg FROM dts.dts_cad_feature_baseline WHERE valid=1 AND project_id=? AND region_id=? ORDER BY id LIMIT 2000";
      p.add(pid); p.add(rid);
    } else if ("process".equals(op)) {
      sql = "SELECT id, scene_id, process_code, process_name, work_type, material_code, direction_type, step_no, psms_stage_code, step_name FROM dts.dts_process_step_mapping WHERE valid=1 AND project_id=? AND region_id=? ORDER BY process_code, step_no LIMIT 1000";
      p.add(pid); p.add(rid);
    } else if ("links".equals(op)) {
      sql = "SELECT id, scene_id, template_code, target_subsystem, object_kind, route_template, enabled FROM dts.dts_cross_system_link_template WHERE valid=1 AND enabled=TRUE AND project_id=? AND region_id=? ORDER BY id LIMIT 500";
      p.add(pid); p.add(rid);
    } else {
      throw new IllegalArgumentException("UNSUPPORTED_OPERATION");
    }

    try (PreparedStatement ps = bind(c, sql, p); ResultSet r = ps.executeQuery()) {
      ResultSetMetaData md = r.getMetaData();
      int cols = md.getColumnCount();
      StringBuilder out = new StringBuilder("{\"ok\":true,\"op\":");
      out.append(esc(op)).append(",\"rows\":[");
      boolean first = true;
      int count = 0;
      while (r.next()) {
        if (!first) out.append(",");
        first = false;
        out.append("{");
        for (int i = 1; i <= cols; i++) {
          if (i > 1) out.append(",");
          String label = md.getColumnLabel(i);
          Object val = r.getObject(i);
          out.append(esc(label)).append(":");
          if (val == null) out.append("null");
          else if (val instanceof Boolean) out.append(val);
          else if (val instanceof Number && !(val instanceof Double && (((Double) val).isNaN() || ((Double) val).isInfinite()))) out.append(val.toString());
          else out.append(esc(val));
        }
        out.append("}");
        count++;
      }
      out.append("],\"count\":").append(count).append("}");
      return out.toString();
    }
  }

  public static void main(String[] args) throws Exception {
    String url = System.getenv("DTS_OPENGAUSS_JDBC_URL");
    String user = System.getenv("DTS_OPENGAUSS_DB_USER");
    String pw = System.getenv("DTS_OPENGAUSS_DB_PASSWORD");
    if (url == null || !url.startsWith("jdbc:postgresql://") || user == null || pw == null || pw.length() < 8) {
      System.out.println("{\"ready\":false,\"error\":\"MISSING_CONFIG\"}");
      System.out.flush();
      return;
    }
    Properties props = new Properties();
    props.setProperty("user", user);
    props.setProperty("password", pw);
    props.setProperty("loginTimeout", "10");
    props.setProperty("connectTimeout", "10");
    props.setProperty("socketTimeout", "15");
    props.setProperty("ApplicationName", "dts-opengauss-readonly-bridge");
    Connection c = DriverManager.getConnection(url, props);
    try { c.setReadOnly(true); } catch (Exception ignore) {}
    System.out.println("{\"ready\":true}");
    System.out.flush();
    BufferedReader br = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
    String line;
    while ((line = br.readLine()) != null) {
      line = line.trim();
      if (line.isEmpty()) continue;
      String id = "", op = "", pid = "", rid = "";
      try {
        // Minimal flat JSON string extractor (keys: id, op, projectId, regionId)
        java.util.regex.Matcher mi = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]*)\"").matcher(line);
        if (mi.find()) id = mi.group(1);
        java.util.regex.Matcher mo = java.util.regex.Pattern.compile("\"op\"\\s*:\\s*\"([a-z]+)\"").matcher(line);
        if (mo.find()) op = mo.group(1);
        java.util.regex.Matcher mp = java.util.regex.Pattern.compile("\"projectId\"\\s*:\\s*\"([^\"]*)\"").matcher(line);
        if (mp.find()) pid = mp.group(1);
        java.util.regex.Matcher mr = java.util.regex.Pattern.compile("\"regionId\"\\s*:\\s*\"([^\"]*)\"").matcher(line);
        if (mr.find()) rid = mr.group(1);
        Map<String, Object> req = new HashMap<>();
        req.put("projectId", pid); req.put("regionId", rid);
        String res;
        try {
          res = runQuery(c, op, req);
        } catch (SQLException sqlEx) {
          // Reconnect once on broken connection (主备切换断线自动重连)
          try { c.close(); } catch (Exception ignore) {}
          c = DriverManager.getConnection(url, props);
          try { c.setReadOnly(true); } catch (Exception ignore) {}
          res = runQuery(c, op, req);
        }
        System.out.println("{\"id\":" + esc(id) + ",\"ok\":true,\"result\":" + res + "}");
      } catch (Exception ex) {
        String msg = String.valueOf(ex.getMessage()).replace("\n", " ");
        if (msg.length() > 200) msg = msg.substring(0, 200);
        System.out.println("{\"id\":" + esc(id) + ",\"ok\":false,\"error\":" + esc(msg) + "}");
      }
      System.out.flush();
    }
    c.close();
  }
}
"""


class OpenGaussReadOnlyBridge:
    """整合库 openGauss 只读桥接器（线程安全，常驻单个子进程）。"""

    def __init__(self, env=None, runner_factory=None):
        self._env = dict(env if env is not None else os.environ)
        self._runner_factory = runner_factory  # test hook: callable(env) -> (proc, lock)
        self._proc = None
        self._lock = threading.Lock()
        self._req_seq = 0
        self._workdir = None
        self._java_env_base = None

    def enabled(self) -> bool:
        return self._env.get("DTS_OPENGAUSS_READ_ENABLED", "0") in ("1", "true", "TRUE", "yes")

    def _validate(self, op: str, project_id: str = "", region_id: str = "") -> dict:
        if op not in ("health", "scenes", "layers", "assets", "cad", "process", "links"):
            raise ValueError("不支持的查询类型")
        pid = (project_id or "").strip()
        rid = (region_id or "").strip()
        if pid and not _IDENT_RE.fullmatch(pid):
            raise ValueError("projectId 编码格式无效")
        if rid and not _IDENT_RE.fullmatch(rid):
            raise ValueError("regionId 编码格式无效")
        return {"op": op, "projectId": pid, "regionId": rid}

    def _ensure_process(self):
        if self._proc is not None and self._proc.poll() is None:
            return
        java_bin = self._env.get("DTS_OPENGAUSS_JAVA_BIN", "java").strip() or "java"
        jdbc_jar = self._env.get("DTS_OPENGAUSS_JDBC_JAR", "").strip()
        jdbc_url = self._env.get("DTS_OPENGAUSS_JDBC_URL", "").strip()
        user = self._env.get("DTS_OPENGAUSS_DB_USER", "").strip()
        pw = self._env.get("DTS_OPENGAUSS_DB_PASSWORD", "")
        if not (jdbc_jar and jdbc_url.startswith("jdbc:postgresql://") and user and len(pw) >= 8 and os.path.isfile(jdbc_jar)):
            raise RuntimeError("整合库只读桥接配置不完整（需正确 JDBC jar、URL 与账号凭据）")

        import tempfile
        if self._workdir is None or not os.path.isdir(self._workdir):
            self._workdir = tempfile.mkdtemp(prefix="dts-og-bridge-")
        src_path = os.path.join(self._workdir, "DtsReadBridge.java")
        with open(src_path, "w", encoding="utf-8") as f:
            f.write(JAVA_BRIDGE_SOURCE)
        javac_bin = os.path.join(os.path.dirname(java_bin), "javac") if os.path.basename(java_bin) == "java" else "javac"
        if not os.path.exists(javac_bin):
            javac_bin = "javac"
        cp = f"{self._workdir}{os.pathsep}{jdbc_jar}"
        c = subprocess.run([javac_bin, "-encoding", "UTF-8", "-cp", jdbc_jar, "-d", self._workdir, src_path],
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=40)
        if c.returncode != 0:
            raise RuntimeError("Java 桥接编译失败: " + c.stderr[-300:])

        env = {k: v for k, v in self._env.items() if k != "DTS_OPENGAUSS_DB_PASSWORD"}
        # Pass DB password only via child process env (not CLI args)
        env["DTS_OPENGAUSS_DB_PASSWORD"] = pw
        env["DTS_OPENGAUSS_DB_USER"] = user
        env["DTS_OPENGAUSS_JDBC_URL"] = jdbc_url
        proc = subprocess.Popen(
            [java_bin, "-cp", cp, "DtsReadBridge"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1, env=env,
        )
        ready_line = proc.stdout.readline().strip()
        self._proc = proc
        if not ready_line or '"ready":true' not in ready_line:
            raise RuntimeError("整合库只读桥接启动失败（连接被拒绝或认证失败）")

    def query(self, op: str, project_id: str = "", region_id: str = "", timeout: float = 20.0) -> dict:
        req = self._validate(op, project_id, region_id)
        if not self.enabled():
            return {"ok": False, "enabled": False, "code": "OPENGAUSS_READ_DISABLED",
                    "message": "整合库只读桥接未启用（DTS_OPENGAUSS_READ_ENABLED=0）"}
        with self._lock:
            try:
                self._ensure_process()
                self._req_seq += 1
                rid = f"r{self._req_seq}"
                payload = json.dumps({"id": rid, **req}, ensure_ascii=False)
                proc = self._proc
                assert proc is not None and proc.stdin is not None and proc.stdout is not None
                proc.stdin.write(payload + "\n")
                proc.stdin.flush()
                # Bounded read so a hung DB socket never blocks HTTP threads forever
                import queue
                q = queue.Queue(maxsize=1)

                def _reader():
                    try:
                        q.put(proc.stdout.readline())
                    except Exception:
                        q.put("")

                import threading as _t
                th = _t.Thread(target=_reader, daemon=True)
                th.start()
                try:
                    line = q.get(timeout=max(1.0, timeout))
                except queue.Empty:
                    self._close_proc()
                    return {"ok": False, "enabled": True, "code": "BRIDGE_TIMEOUT", "message": "整合库查询超时"}
                if not line:
                    self._close_proc()
                    return {"ok": False, "enabled": True, "code": "BRIDGE_UNAVAILABLE", "message": "桥接进程连接中断"}
                data = json.loads(line.strip())
                if not data.get("ok"):
                    return {"ok": False, "enabled": True, "code": "QUERY_REJECTED", "message": data.get("error", "查询失败")}
                return {"ok": True, "enabled": True, **data.get("result", {})}
            except Exception as exc:
                self._close_proc()
                return {"ok": False, "enabled": True, "code": "BRIDGE_ERROR", "message": str(exc)[:200]}

    def get_scene_bundle(self, project_id: str, region_id: str) -> dict:
        """按指定项目与区域读取整合库场景组合（只读，空库返回 count=0 空数组，绝不返回旧区域兜底）。"""
        scenes = self.query("scenes", project_id, region_id)
        if not scenes.get("ok"):
            return scenes
        out = {
            "ok": True,
            "readOnly": True,
            "source": "bpoc_integrated_v10.dts",
            "projectId": project_id,
            "regionId": region_id,
            "scenes": scenes["rows"],
            "sceneCount": len(scenes["rows"]),
            "layers": [],
            "assets": [],
            "processSteps": [],
            "crossSystemLinks": [],
        }
        if scenes["rows"]:
            for key, op in (("layers", "layers"), ("assets", "assets"), ("processSteps", "process"), ("crossSystemLinks", "links")):
                sub = self.query(op, project_id, region_id)
                out[key] = sub["rows"] if sub.get("ok") else []
                out[key + "Count"] = len(out[key])
        else:
            out["layersCount"] = 0
            out["assetsCount"] = 0
            out["processStepsCount"] = 0
            out["crossSystemLinksCount"] = 0
        return out

    def _close_proc(self):
        if self._proc is not None:
            try:
                self._proc.terminate()
            except Exception:
                pass
            self._proc = None

    def close(self):
        with self._lock:
            self._close_proc()
            if self._workdir and os.path.isdir(self._workdir):
                import shutil
                shutil.rmtree(self._workdir, ignore_errors=True)
                self._workdir = None
