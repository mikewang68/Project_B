"""Validate the actual four-object planning export, not simulated/business data."""
from base64 import b64decode
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import re
import sys

EXPECTED = {"asset": 248, "asset-dossier": 248, "component": 1742, "measurement-point": 2269}
TYPES = {"asset": {"code", "name", "type", "area", "owner", "archived", "createdAt", "updatedAt"},
         "asset-dossier": {"assetCode", "manufacturer", "model", "serialNumber", "commissionedOn", "processPosition", "externalCode", "notes", "documents", "version", "updatedAt", "planningReference", "maintenanceBasis"},
         "component": {"code", "assetCode", "parentCode", "name", "category", "manufacturer", "model", "serialNumber", "criticality", "position", "status", "archived", "createdAt", "updatedAt", "installedOn"},
         "measurement-point": {"code", "assetCode", "componentCode", "name", "metric", "unit", "sourceProtocol", "sourceAddress", "sampleIntervalSeconds", "enabled", "archived", "createdAt", "updatedAt", "lowerLimit", "upperLimit", "lowLimit", "highLimit"}}


def load(path):
    src = Path(path).read_bytes()
    if len(src) > 8_000_000:
        raise ValueError("Export too large for reviewed catalog bounds")
    catalog = {t: {} for t in EXPECTED}
    for line in src.decode("utf-8").splitlines():
        kind, key, encoded = line.split("\t")
        if kind not in EXPECTED or not re.fullmatch(r"CAT-[PS]\d{2}-\d{2}(?:-[A-Z0-9_]+)*", key) or key in catalog[kind]:
            raise ValueError("Unexpected or repeated planning key")
        obj = json.loads(b64decode(encoded, validate=True))
        if not isinstance(obj, dict) or (obj.keys() - TYPES[kind]):
            raise ValueError("Unexpected planning object fields: " + kind)
        if obj.get("assetCode" if kind == "asset-dossier" else "code") != key:
            raise ValueError("ID and payload differ")
        catalog[kind][key] = obj
    if {k: len(v) for k, v in catalog.items()} != EXPECTED:
        raise ValueError("Catalog counts differ from the authoritative source inventory")
    assets, dossiers, components, points = (catalog[k] for k in EXPECTED)
    if assets.keys() != dossiers.keys() or any(v.get("archived") for v in assets.values()):
        raise ValueError("Invalid asset/dossier coverage or archived entry")
    for k, v in dossiers.items():
        ref = v.get("planningReference") or {}
        if v.get("documents") != [] or v.get("serialNumber") or v.get("commissionedOn") or v.get("externalCode") or ref.get("family") != k.split("-")[1]:
            raise ValueError("Unexpected attachment, commissioned data, or dossier family mismatch")
    for k, v in components.items():
        if v.get("assetCode") not in assets or not k.startswith(v["assetCode"] + "-") or v.get("parentCode") or v.get("archived") or v.get("serialNumber") not in (None, "", "待确认") or v.get("installedOn"):
            raise ValueError("Component identifier or planning scope differs")
    for k, v in points.items():
        part = components.get(v.get("componentCode"), {})
        if not part or part["assetCode"] != v.get("assetCode") or not k.startswith(part["code"] + "-") or v.get("enabled") is not False or v.get("archived") or v.get("sourceProtocol") != "未映射" or v.get("sourceAddress") != "待确认（未接入）":
            raise ValueError("Point is live, unassociated, or linked to an unexpected source")
    print("CATALOG_SAFE_PLANNING_COUNTS", EXPECTED, "SILOS", sum(k.startswith("CAT-P01-") for k in assets), "SHA256", sha256(src).hexdigest())
    return src


if __name__ == "__main__":
    load(sys.argv[1])
