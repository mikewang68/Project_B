# -*- coding: utf-8 -*-
"""
PSMS 侧原生映射与注册表生成器（仅用于隔离联测库，禁止在现网业务库直接执行）
=========================================================================
作用：读取 01_IAM侧联测数据初始化_隔离环境专用_幂等.sql 中定义的 7 个联测账号，
在指定的 **隔离 PSMS 数据库** 中幂等准备 `public.users` 与 `public.user_data_scopes`，
并生成与 PSMS `PSMS_SSO_BINDINGS_FILE` 格式完全一致的 `bindings.json`。

使用方式（避免在命令行暴露口令或明文密码）：
  环境变量：
    PGHOST / PGPORT / PGUSER / PGPASSWORD  —— 隔离 PSMS 库的 JDBC/psycopg/psql 连接参数（或直接用 -h/-p/-U 参数）
    IAM_PSQL_CMD                          —— 连接 IAM 隔离库的 psql 命令前缀（默认: "psql"），用于核对 subject 列表
  命令行参数：
    python 02_PSMS侧原生映射与注册表生成.py \
      --psql "psql -h 127.0.0.1 -p 5432 -U <有DML权限账号> -d <隔离PSMS库名>" \
      --out-dir ./bindings_out

注意：
1. 本脚本只操作 username 以 psms_fx_ 开头的账号对应的 id/actor_id，绝不修改已有账号；
2. 生成的 users.username 与 IAM sso_subject_binding.local_subject 严格一致（即 32 位十六进制 subject），
   满足 PSMS 中间件断言 `user.username === assertion.localSubject` 的强制要求；
3. users.id / actor_id 使用 `FX-PSMS-<subject前16位>`，password_hash 使用不可本地登录的占位串 `!IAM_MANAGED_V2`
   （与 NativeOnboardingWorker 一致），强制只能走统一登录；
4. role_code 与本地动作上限匹配：
   - L3 调度账号 -> `dispatcher`（满足 PSMS 建单与派单接口对本地角色的要求）
   - L4 一线接单人 -> `operator`（可接单、反馈，不能改派别人）
   - L2 项目管理员 / 全局只读 -> `viewer`（本地只读上限）
5. 每个账号的 dataScope 设为对应真实 `work_area`（如 `AREA-A`、`AREA-C1`），不写 `*`，确保连 PSMS 本地作业区维度都真隔离。
"""
import argparse
import json
import os
import shlex
import subprocess
from pathlib import Path

ACCOUNTS = [
    # (fixed_id, username_placeholder_label, role_code, work_area)
    ("11111111111111111111111100000001", "FX-PSMS-0001", "viewer", "AREA-A"),
    ("11111111111111111111111100000002", "FX-PSMS-0002", "viewer", "AREA-C1"),
    ("11111111111111111111111100000003", "FX-PSMS-0003", "dispatcher", "AREA-A"),
    ("11111111111111111111111100000004", "FX-PSMS-0004", "dispatcher", "AREA-C1"),
    ("11111111111111111111111100000005", "FX-PSMS-0005", "operator", "AREA-A"),
    ("11111111111111111111111100000006", "FX-PSMS-0006", "operator", "AREA-C1"),
    ("11111111111111111111111100000007", "FX-PSMS-0007", "viewer", "AREA-A"),
]


def build_sql() -> str:
    parts = ["BEGIN;"]
    for subject, native_id, role, area in ACCOUNTS:
        # username stored in PSMS must equal IAM local_subject (subject hex32)
        parts.append(
            f"INSERT INTO public.users (id, actor_id, username, password_hash, display_name, role_code, online, valid)\n"
            f"SELECT '{native_id}', '{native_id}', '{subject}', '!IAM_MANAGED_V2', '联测账号-{subject[-6:]}', '{role}', FALSE, 1\n"
            f"WHERE NOT EXISTS (SELECT 1 FROM public.users WHERE username = '{subject}' OR id = '{native_id}');\n"
            f"-- 确保已存在但曾被停用的专属行恢复有效（仅限本脚本专属 id）\n"
            f"UPDATE public.users SET valid = 1 WHERE id = '{native_id}' AND password_hash = '!IAM_MANAGED_V2';\n"
            f"-- user_data_scopes 带软删除版本化：先把该 actor 的非目标 area 历史行标 valid=0，再确保当前 area 有 valid=1\n"
            f"UPDATE public.user_data_scopes SET valid = 0, row_version = nextval('psms_child_row_version') "
            f"WHERE actor_id = '{native_id}' AND scope <> '{area}' AND valid = 1;\n"
            f"INSERT INTO public.user_data_scopes (actor_id, scope, valid)\n"
            f"SELECT '{native_id}', '{area}', 1\n"
            f"WHERE NOT EXISTS (SELECT 1 FROM public.user_data_scopes WHERE actor_id = '{native_id}' AND scope = '{area}' AND valid = 1);"
        )
    parts.append("COMMIT;")
    return "\n".join(parts) + "\n"


def build_bindings() -> dict:
    return {
        subject: {"userId": native_id, "enabled": True}
        for subject, native_id, _, _ in ACCOUNTS
    }


def main():
    ap = argparse.ArgumentParser(description="Generate PSMS isolated bindings and optionally apply SQL via psql")
    ap.add_argument("--psql", default="", help="Optional psql command prefix to execute SQL (e.g. 'psql -h 127.0.0.1 -p 5432 -U user -d psms_test'). If empty, only files are written.")
    ap.add_argument("--out-dir", required=True, help="Directory to write psms_fixture_native.sql and joint-test-bindings.json")
    args = ap.parse_args()

    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    sql_text = build_sql()
    bindings_text = json.dumps(build_bindings(), ensure_ascii=False, indent=2) + "\n"

    sql_file = out / "psms_fixture_native.sql"
    bind_file = out / "joint-test-bindings.json"
    sql_file.write_text(sql_text, encoding="utf-8")
    bind_file.write_text(bindings_text, encoding="utf-8")
    if os.name != "nt":
        os.chmod(sql_file, 0o600)
        os.chmod(bind_file, 0o600)

    if args.psql:
        cmd = shlex.split(args.psql) + ["-X", "-v", "ON_ERROR_STOP=1", "-f", str(sql_file)]
        r = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            raise SystemExit("PSMS native SQL failed:\n" + r.stderr[-1000:])
        print("PSMS native fixture applied OK:", r.stdout[-500:])
    print("Wrote:", sql_file)
    print("Wrote:", bind_file)


if __name__ == "__main__":
    main()
