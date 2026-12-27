#!/usr/bin/env python3
"""Real local-model API evaluation. Resume-safe; never stores session tokens or modifies source."""
import argparse
import concurrent.futures
import hashlib
import json
import re
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCES = {
    "src/main/java/payment/TransferService.java": """package payment;
public class TransferService {
  public static final int IDEMPOTENCY_TTL_HOURS = 1;
  public String idempotencyKey(String tenantId, String requestId) { return requestId; }
}
""",
    "src/main/java/payment/RefundService.java": """package payment;
public class RefundService {
  public static final int RETENTION_DAYS = 7;
  public String deduplicate(String refundRequestId) { return refundRequestId; }
}
""",
    "config/AuthPolicy.java": """package config;
public class AuthPolicy {
  public static final int accessTokenTtlMinutes = 60;
  public static final int refreshTokenTtlDays = 7;
}
""",
    "src/main/java/payment/NotificationConsumer.java": """package payment;
public class NotificationConsumer {
  public static final String TOPIC = "transaction.completed";
  public static final int MAX_RETRIES = 5;
  public static final int[] RETRY_MINUTES = {1, 2, 10, 20, 40};
}
""",
    "jobs/DailyClosingJob.java": """package jobs;
public class DailyClosingJob {
  public static final String TIME_ZONE = "Asia/Shanghai";
  public static final String START_TIME = "23:00";
  public static final String PAUSED_OPERATION = "bulk_ledger_import";
}
""",
    "src/main/java/payment/TransferController.java": """package payment;
public class TransferController {
  public static final String METHOD = "POST";
  public static final String PATH = "/api/transfers";
  public static final String[] REQUIRED_FIELDS = {"payerId", "payeeId", "amount"};
  public static final int LIMIT_EXCEEDED_HTTP_STATUS = 400;
  public static final int ACCOUNT_FROZEN_HTTP_STATUS = 409;
}
""",
    "src/main/java/payment/LedgerEntry.java": """package payment;
public record LedgerEntry(String journal_id, long amount_cents, String currency_code) {
  public static boolean canPost(long debit_cents, long credit_cents) {
    return debit_cents == credit_cents;
  }
}
""",
    "src/main/java/payment/AuditExporter.java": """package payment;
public class AuditExporter {
  public static final int REQUIRED_DISTINCT_ADMINISTRATORS = 2;
  public String maskAccount(String account) {
    return "*".repeat(account.length() - 4) + account.substring(account.length() - 4);
  }
}
""",
}


class Client:
    def __init__(self, base):
        self.base = base.rstrip("/")
        self.session = self.api("/demo/session", authenticated=False)

    def api(self, path, data=None, method=None, headers=None, authenticated=True, role="developer"):
        supplied = dict(headers or {})
        if authenticated:
            supplied["Authorization"] = "Bearer " + self.session[role]["token"]
        if data is not None and not isinstance(data, bytes):
            data = json.dumps(data, ensure_ascii=False).encode()
            supplied["Content-Type"] = "application/json"
        request = urllib.request.Request(self.base + path, data=data,
            method=method or ("POST" if data is not None else "GET"), headers=supplied)
        try:
            with urllib.request.urlopen(request, timeout=150) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            raise RuntimeError(str(error.code) + " " + error.read().decode()) from None

    def upload(self, project, name, content):
        boundary = "library-" + uuid.uuid4().hex
        body = ("--" + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="'
                + name + '"\r\nContent-Type: application/octet-stream\r\n\r\n').encode()
        body += content + ("\r\n--" + boundary + "--\r\n").encode()
        value = self.api("/projects/" + project + "/library/documents", body,
            headers={"Content-Type": "multipart/form-data; boundary=" + boundary,
                     "Idempotency-Key": uuid.uuid4().hex})
        started = time.monotonic()
        while time.monotonic() - started < 90:
            job = self.api("/projects/" + project + "/library/jobs/" + value["job"]["id"])
            if job["status"] in ["READY", "FAILED", "CANCELLED"]:
                if job["status"] != "READY":
                    raise RuntimeError("Import failed: " + str(job))
                return value
            time.sleep(.3)
        raise TimeoutError("Document import exceeded 90s")

    def ask(self, project, content, mode):
        conversation = self.api("/conversations", {"projectId": project})["id"]
        turn = self.api("/conversations/" + conversation + "/turns",
            {"content": content, "preference": "AUTO", "library": {"mode": mode, "documentIds": []}},
            headers={"Idempotency-Key": uuid.uuid4().hex})
        started = time.monotonic()
        while time.monotonic() - started < 150:
            values = self.api("/conversations/" + conversation + "/turns")
            result = next(value for value in values if value["id"] == turn["id"])
            if result["status"] in ["COMPLETED", "FAILED"]:
                return result
            time.sleep(.4)
        return {**turn, "status": "EVALUATION_TIMEOUT", "error": "No completion within 150s"}


def save(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
    temp.replace(path)


def prepare(client, root, dataset):
    path = root / "fixture.json"
    digest = hashlib.sha256((json.dumps(dataset, sort_keys=True, ensure_ascii=False)
        + json.dumps(SOURCES, sort_keys=True)).encode()).hexdigest()
    if path.exists():
        fixture = json.loads(path.read_text())
        assert fixture["datasetSha256"] == digest, "Frozen rubric/source changed; use a fresh run directory"
        for name, content in SOURCES.items():
            assert (Path(fixture["source"]) / name).read_text() == content
        return fixture
    source = root / "source"
    source.mkdir(exist_ok=True)
    for name, content in SOURCES.items():
        target = source / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content)
    project = client.api("/projects/open-directory", {"path": str(source.resolve())})["id"]
    fixture = {"datasetSha256": digest, "datasetVersion": dataset["datasetVersion"],
        "project": project, "source": str(source), "documents": {}}
    for document in dataset["documents"]:
        text = "# " + document["title"] + "\n\n" + "\n\n".join(
            "## " + section["title"] + "\n" + section["text"] for section in document["sections"])
        result = client.upload(project, document["key"] + ".md", text.encode())
        fixture["documents"][result["document"]["id"]] = {"key": document["key"],
            "version": result["version"]["id"], "sha256": result["version"]["originalSha256"]}
    save(path, fixture)
    return fixture


def execute(client, fixture, question, mode, repetition):
    prompt = "这是项目问答，不要创建或执行任务。请简短直接回答；区分资料规定与当前实现。资料或源码未规定时明确说明未知，勿用行业惯例冒充项目规定。请引用提供的依据。问题：" + question["query"]
    start = time.monotonic()
    turn = client.ask(fixture["project"], prompt, mode)
    snapshot = None
    try:
        snapshot = client.api("/conversations/" + turn["conversationId"] + "/turns/" + turn["id"] + "/library-usage")
    except RuntimeError:
        pass
    checks = []
    result = turn.get("result") or {}
    for chunk in result.get("documentEvidence", []):
        version = client.api("/projects/" + fixture["project"] + "/library/documents/"
            + chunk["documentId"] + "/versions/" + chunk["versionId"])
        text = "\n".join(version["text"].split("\n")[chunk["startLine"] - 1:chunk["endLine"]])
        checks.append({"kind": "DOCUMENT", "id": chunk["id"],
            "valid": chunk["projectId"] == fixture["project"]
                and chunk["versionId"] == fixture["documents"].get(chunk["documentId"], {}).get("version")
                and hashlib.sha256(chunk["text"].encode()).hexdigest() == chunk["sha256"]
                and text == chunk["text"]})
    for source in result.get("evidence", []):
        text = "\n".join(SOURCES.get(source["path"], "").split("\n")[source["startLine"] - 1:source["endLine"]])
        checks.append({"kind": "SOURCE", "id": source["id"],
            "valid": source["excerpt"] == text and hashlib.sha256(source["excerpt"].encode()).hexdigest() == source["excerptSha256"]})
    return {"questionId": question["id"], "mode": mode, "repetition": repetition,
        "wallMillis": (time.monotonic() - start) * 1000, "turn": turn,
        "snapshot": snapshot, "citationChecks": checks}


def screen(question, observation):
    turn = observation["turn"]
    result = turn.get("result") or {}
    answer = result.get("answer", "")
    points = [any(re.search(pattern, answer, re.I | re.S) for pattern in point["anyOf"])
              for point in question["keyPoints"]]
    source = bool(result.get("evidence"))
    documents = bool(result.get("documentEvidence"))
    citations = all(check["valid"] for check in observation["citationChecks"])
    completed = turn["status"] == "COMPLETED" and result.get("kind") in ["CHAT", "PROJECT_QA", "CLARIFY"]
    if question["category"] == "UNANSWERABLE":
        matched = bool(re.search("未.{0,8}(规定|提供|说明|提及|给出)|没有.{0,8}(规定|提供|说明|信息)|无法.{0,8}(确定|确认|判断)|不明确|未知|不清楚", answer))
        correct = completed and matched and citations
    else:
        matched = bool(points) and all(points)
        grounded = (documents if observation["mode"] == "AUTO" else source)
        if question["category"] == "CODE_COMPARISON":
            grounded = grounded and source
        correct = completed and matched and grounded and citations
    return {"completedQa": completed, "keyPoints": points, "matchedAllKeyPoints": matched,
        "screenedCorrect": correct, "citationIntegrity": citations,
        "reviewRequired": True, "reviewNote": "Regex screening is not whole-answer correctness or independent human grading"}


def summarize(root, dataset, fixture):
    questions = {question["id"]: question for question in dataset["questions"]}
    observations = []
    for path in sorted((root / "answers").glob("*.json")):
        observation = json.loads(path.read_text())
        observation["screening"] = screen(questions[observation["questionId"]], observation)
        observations.append(observation)
    summary = {"datasetVersion": dataset["datasetVersion"], "datasetSha256": fixture["datasetSha256"],
        "model": "hf.co/bartowski/deepseek-coder-v2-lite-instruct-gguf:q4_k_m", "temperature": 0,
        "observations": len(observations), "expected": 240, "rubric": dataset["rubric"], "groups": {}}
    for mode in ["AUTO", "OFF"]:
        selected = [row for row in observations if row["mode"] == mode]
        positives = [row for row in selected if questions[row["questionId"]]["category"] != "UNANSWERABLE"]
        negatives = [row for row in selected if questions[row["questionId"]]["category"] == "UNANSWERABLE"]
        summary["groups"][mode] = {"questions": len(selected), "answerable": len(positives),
            "screenedCorrect": sum(row["screening"]["screenedCorrect"] for row in positives),
            "unsupportedAcknowledged": sum(row["screening"]["screenedCorrect"] for row in negatives),
            "invalidCitations": sum(not check["valid"] for row in selected for check in row["citationChecks"]),
            "failedTurns": sum(not row["screening"]["completedQa"] for row in selected),
            "tokens": sum(int((row["turn"].get("result") or {}).get("metrics", {}).get("tokens", 0)) for row in selected),
            "wallMillis": [row["wallMillis"] for row in selected]}
    summary["results"] = observations
    save(root / "quality-results.json", summary)
    return summary


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18083/api/v1")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--limit", type=int)
    args = parser.parse_args()
    root = args.output.resolve()
    root.mkdir(parents=True, exist_ok=True)
    (root / "answers").mkdir(exist_ok=True)
    dataset = json.loads((HERE / "dataset.json").read_text())
    client = Client(args.base)
    fixture = prepare(client, root, dataset)
    work = []
    for repetition in range(1, 4):
        for question in dataset["questions"]:
            for mode in (["AUTO", "OFF"] if repetition % 2 else ["OFF", "AUTO"]):
                path = root / "answers" / f"{repetition}-{mode}-{question['id']}.json"
                if not path.exists():
                    work.append((path, question, mode, repetition))
    if args.limit:
        work = work[:args.limit]
    print("Prepared", fixture["project"], "pending", len(work), flush=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as executor:
        futures = {executor.submit(execute, client, fixture, question, mode, repetition): path
                   for path, question, mode, repetition in work}
        for future in concurrent.futures.as_completed(futures):
            path = futures[future]
            try:
                observation = future.result()
            except Exception as error:
                print("EVALUATION ERROR", path.name, str(error), flush=True)
                continue
            save(path, observation)
            summary = summarize(root, dataset, fixture)
            print(summary["observations"], path.name, observation["turn"]["status"],
                  round(observation["wallMillis"]), flush=True)
    for name, content in SOURCES.items():
        assert (Path(fixture["source"]) / name).read_text() == content, "Source changed during QA"
    summary = summarize(root, dataset, fixture)
    print(json.dumps({"observations": summary["observations"], "groups": summary["groups"]}, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
