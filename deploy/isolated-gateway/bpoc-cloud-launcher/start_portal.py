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

# Session stability hardening: retry once on transient IAM outage/5xx before fail-closed revoke
# (idempotent when running against a newer /app/e21_bff.py that already includes the retry logic).
_old_session_check = """                    if sess.get("userContext") is not None:
                        try:
                            result, _ = sso_request_json(IAM_BASE_URL + IAM_CONTEXT_PATH + "/auth/me",
                                headers={"Authorization": "Bearer " + sess["token"]})
                            data = result.get("data", {})
                            context = data.get("userContext")
                            if result.get("code") != 0 or data.get("user", {}).get("id") != sess["user"].get("id"):
                                raise ValueError("Portal principal mismatch")
                            full, readonly, mode = scope_session_flags(context)
                            sess.update(user=data["user"], roles=data.get("roles", []),
                                permissions=data.get("permissions", []), userContext=context,
                                superAdmin=full, readOnly=readonly, accessMode=mode)
                        except Exception:
                            # No stale authorization or context is returned on an outage or revoke.
                            revoke_session(sid)
                            return None, None"""

_new_session_check = """                    if sess.get("userContext") is not None:
                        from cross_domain_sso import Denied as _SsoDenied
                        _last_err = None
                        for _attempt in range(2):
                            try:
                                result, _ = sso_request_json(IAM_BASE_URL + IAM_CONTEXT_PATH + "/auth/me",
                                    headers={"Authorization": "Bearer " + sess["token"]})
                                data = result.get("data", {})
                                context = data.get("userContext")
                                if result.get("code") != 0 or data.get("user", {}).get("id") != sess["user"].get("id"):
                                    raise ValueError("Portal principal mismatch")
                                full, readonly, mode = scope_session_flags(context)
                                sess.update(user=data["user"], roles=data.get("roles", []),
                                    permissions=data.get("permissions", []), userContext=context,
                                    superAdmin=full, readOnly=readonly, accessMode=mode)
                                _last_err = None
                                break
                            except _SsoDenied as _failure:
                                _last_err = _failure
                                if _failure.status in (401, 403):
                                    break
                                if _attempt == 0:
                                    time.sleep(0.25)
                            except ValueError as _failure:
                                _last_err = _failure
                                break
                            except Exception as _failure:
                                _last_err = _failure
                                if _attempt == 0:
                                    time.sleep(0.25)
                        if _last_err is not None:
                            revoke_session(sid)
                            return None, None"""

if _old_session_check in code:
    code = code.replace(_old_session_check, _new_session_check, 1)

g = {"__name__": "__main__", "__file__": src_path}
exec(compile(code, src_path, "exec"), g)
