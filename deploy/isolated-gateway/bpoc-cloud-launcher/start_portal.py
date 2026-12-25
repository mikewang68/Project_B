import os

base = os.environ.get("BASE_DIR", "/var/lib/bff")
os.makedirs(base + "/artifacts/frontend", exist_ok=True)
link = base + "/artifacts/frontend/portal"
if os.path.lexists(link) and not os.path.isdir(link):
    os.remove(link)
if not os.path.lexists(link):
    os.symlink("/etc/portal-frontend", link)

src_path = "/app/e21_bff.py"
code = open(src_path, encoding="utf-8").read()

iam_hostport = "iam.bpoc-cloud.svc.cluster.local:28184"
sys_hostport = "sys.bpoc-cloud.svc.cluster.local:20982"
code = code.replace("127.0.0.1:{IAM_PORT}", iam_hostport)
code = code.replace("127.0.0.1:{SYS_PORT}", sys_hostport)
code = code.replace('"entryBaseUrl": base_url,', '"entryBaseUrl": "https://dts.bpoc.internal/dts/",')  # DTS SSO HARDEN
code = code.replace('"ssoEnabled": False,', '"ssoEnabled": True,')  # DTS SSO HARDEN
code = code.replace('"stableMenuKey": "DTS:workbench",', '"stableMenuKey": "DTS:home",')  # DTS MENU KEY ALIGN
code = code.replace('"dts:workbench:view"', '"dts:scene:view"')  # DTS PERM CODE ALIGN

g = {"__name__": "__main__", "__file__": src_path}
exec(compile(code, src_path, "exec"), g)
