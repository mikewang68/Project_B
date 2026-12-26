"""Run a separate, always-on, loopback-only EHMS preview. No shared DB, IAM, MQ or cloud AI."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "source/backend/target/ehm-demo-0.1.0.jar"
WEB = ROOT / "web"
RUNTIME = ROOT / ".local/catalog-host"


def create_private(path, value):
    if path.is_symlink():
        raise SystemExit("Refusing symbolic link: " + path.name)
    if not path.exists():
        with path.open("x", encoding="utf-8") as handle:
            handle.write(value)
    if not path.is_file() or path.stat().st_uid != os.getuid() or path.stat().st_mode & 0o077:
        raise SystemExit("Expected an owner-only regular file: " + path.name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify files without starting or creating data")
    args = parser.parse_args()
    java = shutil.which("java")
    if not java or not (WEB / "catalog-simulation.js").is_file():
        raise SystemExit("Java 17 and the matching web directory are required.")
    with zipfile.ZipFile(JAR) as app:
        app.getinfo("BOOT-INF/classes/com/bproject/ehm/asset/localcatalog/CatalogSimulation.class")
        if not any(name.startswith("BOOT-INF/lib/h2-") for name in app.namelist()):
            raise SystemExit("Rebuild with the simulation-local profile.")
    if args.check:
        print("Simulation JAR and frontend present. Check java -version separately (17+).")
        return
    if not sys.platform.startswith("linux") or os.getuid() == 0:
        raise SystemExit("Use a dedicated non-root account on an approved Linux test host.")
    os.umask(0o077)
    if RUNTIME.parent.is_symlink() or RUNTIME.is_symlink():
        raise SystemExit("Refusing linked runtime directories.")
    RUNTIME.mkdir(mode=0o700, parents=True, exist_ok=True)
    if RUNTIME.stat().st_uid != os.getuid() or RUNTIME.stat().st_mode & 0o077:
        raise SystemExit("The preview directory must be private and owned by the service account.")
    os.chdir(RUNTIME)
    accounts = RUNTIME / "accounts.private.json"
    password = RUNTIME / "database.password"
    if (RUNTIME / "data").exists() and not (accounts.exists() and password.exists()):
        raise SystemExit("Existing preview data found without its credentials. Restore the matching private files.")
    create_private(accounts, json.dumps([
        dict(username=name, password=secrets.token_hex(24), displayName=name, role=role)
        for name, role in (("simadmin", "SUPER_ADMIN"), ("simviewer", "USER"))
    ]))
    create_private(password, secrets.token_hex(32))
    create_private(RUNTIME / "catalog-run.enabled", "")
    env = {key: os.environ[key] for key in ("PATH", "LANG", "TZ") if key in os.environ}
    env.update(EHM_SIM_DB_PASSWORD=password.read_text(encoding="utf-8").strip(),
               EHM_SIM_BOOTSTRAP_FILE=str(accounts), EHM_SIM_WEB_LOCATION=WEB.as_uri() + "/")
    os.execve(java, [java, "-Xms128m", "-Xmx768m", "-Dfile.encoding=UTF-8", "-jar", str(JAR),
                     "--spring.profiles.active=server,simulation-local", "--server.port=18295",
                     "--server.address=127.0.0.1", "--ehm.cors.allowed-origins=http://127.0.0.1:18295",
                     "--ehm.simulation.enabled=false", "--ehm.demo-workspace.enabled=false",
                     "--ehm.ai.enabled=false", "--ehm.case-ai.enabled=false", "--ehm.device-ai.enabled=false",
                     "--ehm.local-equipment-catalog.enabled=true"], env)


if __name__ == "__main__":
    main()
