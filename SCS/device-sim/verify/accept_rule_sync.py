#!/usr/bin/env python3
"""Verify SCS rule publishing against the local edge rule simulator."""

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


NODES = ("EDGE-01", "EDGE-02", "EDGE-03", "EDGE-04")


def request(origin, path, method="GET", body=None, expected=200):
    headers = {"X-Trace-Id": f"scs-rule14-{uuid4().hex[:12]}"}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    started = time.monotonic()
    try:
        response = urlopen(Request(origin + path, data=data, headers=headers, method=method), timeout=12)
    except HTTPError as error:
        response = error
    with response:
        result = {"http": response.status, "traceId": response.headers.get("X-Trace-Id", headers["X-Trace-Id"]),
                  "elapsedMs": round((time.monotonic() - started) * 1000), "body": json.load(response)}
    assert result["http"] == expected, (method, path, result)
    return result


def node_states(response):
    return {node["node"]: [node["version"], node["state"]] for node in response["body"]["edgeNodes"]}


def publish_in_browser(origin, output, rule_id, operation, stage, status):
    from playwright.sync_api import expect, sync_playwright

    permissions = [f"safety:module:rule:{action}" for action in ("view", "edit", "approve", "execute")]
    with sync_playwright() as engine:
        browser = engine.chromium.launch()
        page = browser.new_page(viewport={"width": 1440, "height": 1000})
        page.route("**/api/v1/auth/me", lambda route: route.fulfill(json={
            "id": "accept-rule14", "name": "本机规则验收", "role": "安全员", "team": "安监组", "online": True,
            "readOnly": False, "csrfToken": "", "permissions": permissions,
            "menuOperations": {"SCS:rules": ["VIEW", "ADD", "EDIT", "CONFIRM"]},
        }))
        page.goto(origin + "/rules", wait_until="domcontentloaded", timeout=45000)
        page.get_by_text(rule_id, exact=True).click(timeout=20000)
        page.get_by_role("button", name=operation, exact=True).click()
        dialog = page.locator(".rule-publish-dialog")
        endpoint = "publish" if operation == "发布" else "redeliver"
        with page.expect_response(lambda response: response.url.endswith(f"/rules/{rule_id}/{endpoint}")) as reply:
            dialog.get_by_role("button", name="确认发布", exact=True).click()
        response = reply.value
        assert response.status == 200, (endpoint, response.status, response.text())
        result = {"http": response.status, "traceId": response.headers.get("x-trace-id"), "body": response.json()}
        expect(dialog.get_by_role("status")).to_have_text(status)
        if stage == "mixed":
            expect(dialog.locator('[data-state="failed"]')).to_contain_text("下发失败")
            expect(dialog.locator('[data-state="unconfirmed"]')).to_contain_text("未确认")
            expect(dialog.locator('[data-state="failed"]')).to_contain_text("v1.0")
            expect(dialog.locator('[data-state="unconfirmed"]')).to_contain_text("v1.0")
        else:
            expect(dialog.locator('[data-state="synced"]')).to_have_count(4)
        page.screenshot(path=output / f"rule14-{stage}.png")
        browser.close()
    return result


def verify(scs, simulator, output, web=None):
    rules = "/api/v1/rules"
    initial = [{"label": "预警距离", "value": "15m"}, {"label": "严重距离", "value": "6m"}]
    updated = [initial[0], {"label": "严重距离", "value": "6.5m"}]
    created = request(scs, rules, "POST", {"name": "钢材交接区防撞阈值（本机验收）", "category": "设备安全",
                                          "areas": ["REBAR_HANDOVER"], "risk": "SEVERE", "params": initial,
                                          "actions": ["告警记录", "声光提示"], "submitReview": True})
    rule_id = created["body"]["id"]
    path = f"{rules}/{rule_id}"

    def post(operation, body=None, expected=200):
        return request(scs, f"{path}/{operation}", "POST", body or {}, expected)

    def read_nodes():
        return {node: request(simulator, f"/nodes/{node}/rules/{rule_id}")["body"] for node in NODES}

    initial_approval = post("approve")
    baseline = post("publish")
    assert baseline["body"]["statusCode"] == "ACTIVE"
    assert node_states(baseline) == {node: ["v1.0", "synced"] for node in NODES}
    initial_nodes = read_nodes()
    for state in initial_nodes.values():
        assert state["appliedVersion"] == "v1.0" and state["applications"] == 1

    draft = request(scs, path, "PUT", {"asNewVersion": True, "submitReview": True, "params": updated})
    assert draft["body"]["version"] == "v1.1"
    version_approval = post("approve")
    if web:
        partial = publish_in_browser(web, output, rule_id, "发布", "mixed", "2 / 4 节点已同步，规则版本异常")
    else:
        partial = post("publish")
    assert partial["body"]["platformVersion"] == "v1.1" and partial["body"]["statusCode"] == "MISMATCH"
    assert node_states(partial) == {"EDGE-01": ["v1.1", "synced"], "EDGE-02": ["v1.0", "failed"],
                                    "EDGE-03": ["v1.0", "unconfirmed"], "EDGE-04": ["v1.1", "synced"]}
    partial_nodes = read_nodes()
    assert partial_nodes["EDGE-02"]["appliedVersion"] == "v1.0"
    assert partial_nodes["EDGE-03"]["appliedVersion"] == "v1.1"
    detail_before_retry = request(scs, path)
    assert node_states(detail_before_retry) == node_states(partial)

    unknown_node = post("redeliver", {"nodeId": "EDGE-99"}, expected=422)
    rejected_retry = post("redeliver", {"nodeId": "EDGE-02"})
    assert node_states(rejected_retry)["EDGE-02"] == ["v1.1", "synced"]
    assert node_states(rejected_retry)["EDGE-03"] == ["v1.0", "unconfirmed"]
    assert rejected_retry["body"]["statusCode"] == "MISMATCH"
    if web:
        recovered = publish_in_browser(web, output, rule_id, "重新下发", "recovered", "4 / 4 节点已同步，规则已生效")
    else:
        recovered = post("redeliver", {"nodeId": "EDGE-03"})
    assert recovered["body"]["statusCode"] == "ACTIVE"
    assert node_states(recovered) == {node: ["v1.1", "synced"] for node in NODES}
    repeated = post("redeliver", {"nodeId": "EDGE-03"})
    assert node_states(repeated) == node_states(recovered)
    final_nodes = read_nodes()
    for state in final_nodes.values():
        assert state["appliedVersion"] == "v1.1" and state["applications"] == 2
        assert [{"label": item["label"], "value": item["value"]} for item in state["parameters"]] == updated

    evidence = {"verifiedAt": datetime.now(timezone.utc).isoformat(), "ruleId": rule_id, "browser": bool(web),
                "initialApproval": initial_approval, "baseline": baseline, "initialNodes": initial_nodes,
                "draft": draft, "versionApproval": version_approval, "partial": partial, "partialNodes": partial_nodes,
                "detailBeforeRetry": detail_before_retry, "unknownNode": unknown_node, "rejectedRetry": rejected_retry,
                "recovered": recovered, "repeated": repeated, "finalNodes": final_nodes}
    (output / "rule14-acceptance.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"{rule_id}: v1.0/v1.1, rejected/unconfirmed, per-node retry and duplicate verified", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scs-port", type=int, default=17790)
    parser.add_argument("--sim-port", type=int, default=15111)
    parser.add_argument("--web-port", type=int, help="Optional local preview with the SCS API proxy")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    web = f"http://127.0.0.1:{args.web_port}" if args.web_port else None
    verify(f"http://127.0.0.1:{args.scs_port}", f"http://127.0.0.1:{args.sim_port}", args.output, web)


if __name__ == "__main__":
    main()
