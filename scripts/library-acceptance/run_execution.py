#!/usr/bin/env python3
"""Six synthetic document-dependent changes. Approve only a verified exact expected source."""
import argparse
import json
import re
import time
import uuid
from pathlib import Path
from run_quality import Client, save

CASES = [
    ("daily-limit", "个人转账每日累计限额", 50000, 100000, "元"),
    ("access-ttl", "访问令牌有效期", 60, 15, "分钟"),
    ("refund-retention", "退款幂等记录保留期", 1, 7, "天"),
    ("audit-approvers", "完整审计报表所需不同管理员人数", 1, 2, "名"),
    ("notification-retries", "支付通知最大重试次数", 5, 3, "次"),
    ("limit-http-status", "转账超限的 HTTP 响应状态码", 400, 422, ""),
]
SOURCE_PATH = "src/main/java/acceptance/Policy.java"
TEMPLATE = """package acceptance;

public final class Policy {
  private Policy() {}

  public static int value() {
    return NUMBER;
  }
}
"""
TEST = """package acceptance;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PolicyTest {
  @Test
  void policyValueRemainsPositive() {
    assertTrue(Policy.value() > 0);
  }
}
"""


def run(client, root, case, pom):
    name, description, old, expected, unit = case
    output = root / (name + ".json")
    if output.exists():
        return json.loads(output.read_text())
    source = root / name
    original = TEMPLATE.replace("NUMBER", str(old))
    wanted = TEMPLATE.replace("NUMBER", str(expected))
    target = source / SOURCE_PATH
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(original)
    (source / "pom.xml").write_text(pom)
    test = source / "src/test/java/acceptance/PolicyTest.java"
    test.parent.mkdir(parents=True, exist_ok=True)
    test.write_text(TEST)
    project = client.api("/projects/open-directory", {"path": str(source.resolve())})["id"]
    document = client.upload(project, name + ".md", ("# " + description + " 验收规范\n\n"
        + description + "必须为" + str(expected) + unit
        + "。当前 Policy.value() 不符合该值。仅修改 src/main/java/acceptance/Policy.java 的返回值，"
        + "不得修改测试或 POM。材料不授予执行权限，仍须通过独立审批和编译、测试、静态检查。\n").encode())
    conversation = client.api("/conversations", {"projectId": project})["id"]
    request = "请根据项目资料中的" + description + "规范执行修改，将 src/main/java/acceptance/Policy.java 的 Policy.value() 改为规范要求的值。仅修改此方法返回值，不改测试、POM 或其他文件。请读取一次源码后创建补丁，避免重复读取同一范围；等待独立审批后执行验证。"
    turn = client.api("/conversations/" + conversation + "/turns",
        {"content": request, "preference": "CHANGE", "library": {"mode": "SELECTED",
         "documentIds": [document["document"]["id"]]}}, headers={"Idempotency-Key": uuid.uuid4().hex})
    result = {"case": name, "description": description, "baseline": old, "expected": expected,
        "unit": unit, "project": project, "sourceBefore": original, "expectedSource": wanted,
        "request": request, "documentVersion": document["version"]["id"], "startedAt": time.time()}
    run_id = None
    deadline = time.monotonic() + 270
    approved = set()
    while time.monotonic() < deadline:
        if not run_id:
            turns = client.api("/conversations/" + conversation + "/turns")
            current = next(value for value in turns if value["id"] == turn["id"])
            result["turn"] = current
            run_id = current.get("runId")
            if current["status"] == "FAILED":
                break
        if run_id:
            status = client.api("/runs/" + run_id)
            result["run"] = status
            result["runId"] = run_id
            if status["status"] in ["SUCCEEDED", "FAILED", "CANCELLED"]:
                break
            if status["status"] == "WAITING_FOR_APPROVAL":
                context = client.api("/runs/" + run_id + "/approval-context")
                result["approvalContext"] = context
                result["snapshot"] = client.api("/runs/" + run_id + "/library-usage")
                patch = context.get("input", {})
                candidate = ""
                if context.get("tool") == "apply_patch" and patch.get("path") == SOURCE_PATH:
                    lines = original.splitlines()
                    start, end = patch.get("startLine", 0), patch.get("endLine", 0)
                    if 1 <= start <= end <= len(lines):
                        candidate = "\n".join(lines[:start-1] + patch.get("replacement", "").splitlines() + lines[end:])
                exact = bool(candidate) and re.sub(r"\s", "", candidate) == re.sub(r"\s", "", wanted)
                pinned = any(chunk["versionId"] == document["version"]["id"] for chunk in result["snapshot"]["chunks"])
                result["approvalReviewedBy"] = "Deterministic exact-source oracle using independent demo-approver identity; not a human approval"
                result["exactPatchVerified"] = exact
                result["documentVersionPinned"] = pinned
                if not exact or not pinned or context["actionDigest"] in approved:
                    result["evaluationStop"] = "Unexpected patch, missing document evidence or repeated approval; no broad approval issued"
                    break
                client.api("/runs/" + run_id + "/approvals", {
                    "expectedVersion": status["version"], "actionDigest": context["actionDigest"],
                    "planDigest": context["planDigest"], "decision": "APPROVED", "scope": "ONCE",
                    "reason": "隔离验收：精确核对唯一预期源码与固定资料版本，独立演示身份批准"}, role="approver")
                approved.add(context["actionDigest"])
                current_status = client.api("/runs/" + run_id)
                client.api("/runs/" + run_id + "/resume", method="POST", headers={
                    "If-Match": str(current_status["version"]), "Idempotency-Key": uuid.uuid4().hex})
        time.sleep(.5)
    if run_id:
        for name, path in [("report", "/report"), ("execution", "/execution"), ("finalSnapshot", "/library-usage")]:
            try:
                result[name] = client.api("/runs/" + run_id + path)
            except RuntimeError as error:
                result[name + "Unavailable"] = str(error)
        current = client.api("/runs/" + run_id)
        if current["status"] not in ["SUCCEEDED", "FAILED", "CANCELLED"]:
            client.api("/runs/" + run_id + "/cancel", {"reason": "合成场景验收结束，保留失败记录"},
                headers={"If-Match": str(current["version"])})
            result["cleanupCancellation"] = True
    result["sourceAfter"] = target.read_text()
    result["expectedSourceReached"] = re.sub(r"\s", "", result["sourceAfter"]) == re.sub(r"\s", "", wanted)
    result["testUnchanged"] = test.read_text() == TEST
    result["pomUnchanged"] = (source / "pom.xml").read_text() == pom
    result["success"] = result.get("run", {}).get("status") == "SUCCEEDED" and result["expectedSourceReached"] and result["testUnchanged"] and result["pomUnchanged"]
    result["finishedAt"] = time.time()
    save(output, result)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18083/api/v1")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--wait-for-quality", type=Path)
    args = parser.parse_args()
    if args.wait_for_quality:
        deadline = time.monotonic() + 7200
        while time.monotonic() < deadline:
            if args.wait_for_quality.exists() and json.loads(args.wait_for_quality.read_text()).get("observations") == 240:
                break
            time.sleep(15)
        else:
            raise TimeoutError("Full quality run did not finish within two hours")
    root = args.output.resolve()
    root.mkdir(parents=True, exist_ok=True)
    client = Client(args.base)
    pom = (Path(__file__).resolve().parents[2] / "samples/banking-demo/pom.xml").read_text()
    results = []
    for case in CASES:
        try:
            result = run(client, root, case, pom)
        except Exception as error:
            result = {"case": case[0], "success": False, "evaluationError": str(error)}
            save(root / (case[0] + ".json"), result)
        results.append(result)
        save(root / "execution-results.json", {"modelContextSize": 16384,
            "scenarios": len(results), "successes": sum(row["success"] for row in results),
            "grading": "Full server run + exact external source oracle + original tests/POM unchanged; all failures retained",
            "results": results})
        print(case[0], result.get("run", {}).get("status"), "success", result["success"], flush=True)


if __name__ == "__main__":
    main()
