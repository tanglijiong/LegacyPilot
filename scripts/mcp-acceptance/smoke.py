#!/usr/bin/env python3
"""Official SDK against real JAR + isolated demo service; synthetic fixtures, no model or approvals."""
import argparse
import asyncio
import hashlib
import importlib.metadata
import json
import os
from pathlib import Path
import time
import urllib.error
import urllib.request
import uuid

from mcp import Client, StdioServerParameters


class Demo:
    def __init__(self, base):
        self.base = base.rstrip("/")
        session = self.api("/demo/session", authenticated=False)
        self.token = session["developer"]["token"]

    def api(self, path, value=None, method=None, headers=None, authenticated=True):
        headers = dict(headers or {})
        if authenticated:
            headers["Authorization"] = "Bearer " + self.token
        if value is not None and not isinstance(value, bytes):
            value = json.dumps(value, ensure_ascii=False).encode()
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.base + path, data=value, headers=headers,
                                        method=method or ("POST" if value is not None else "GET"))
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            raise RuntimeError("Fixture API failed with HTTP " + str(error.code)) from None

    def upload(self, project, name, content, document=None):
        boundary = "mcp-acceptance-" + uuid.uuid4().hex
        body = ("--" + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="'
                + name + '"\r\nContent-Type: application/octet-stream\r\n\r\n').encode() + content
        suffix = "/library/documents"
        if document:
            suffix += "/" + document["id"] + "/versions"
            body += ("\r\n--" + boundary + '\r\nContent-Disposition: form-data; name="expectedVersion"\r\n\r\n'
                     + str(document["version"])).encode()
        body += ("\r\n--" + boundary + "--\r\n").encode()
        result = self.api("/projects/" + project + suffix, body,
                          headers={"Content-Type": "multipart/form-data; boundary=" + boundary,
                                   "Idempotency-Key": uuid.uuid4().hex})
        for _ in range(150):
            job = self.api("/projects/" + project + "/library/jobs/" + result["job"]["id"])
            if job["status"] == "READY":
                return result
            if job["status"] in ("FAILED", "CANCELLED"):
                raise RuntimeError("Fixture import failed: " + job["status"])
            time.sleep(.2)
        raise TimeoutError("Fixture import did not finish")


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def prepare(args, demo):
    source = args.output / ("synthetic-project-" + uuid.uuid4().hex[:8])
    source.mkdir(parents=True, exist_ok=True)
    code = source / "Policy.java"
    code.write_text("public class Policy {\n  // daily limit in yuan\n  int dailyLimit = 50000;\n}\n")
    project = demo.api("/projects/open-directory", {"path": str(source.resolve())})["id"]
    other = args.output / ("other-project-" + uuid.uuid4().hex[:8])
    other.mkdir(exist_ok=True)
    (other / "app.py").write_text("print('separate project')\n")
    other_project = demo.api("/projects/open-directory", {"path": str(other.resolve())})["id"]
    document = demo.upload(project, "policy.md", "# 转账规范\n个人 daily limit 为 100000 元。\n".encode())
    foreign = demo.upload(other_project, "other.md", "# Private fixture\nOther project rule.\n".encode())
    formats = []
    for name in ("rules.docx", "rules.pdf"):
        path = args.formats_dir / name
        if not path.is_file():
            raise FileNotFoundError("Generate format fixtures with DocumentParserWorkerTest before this smoke test")
        formats.append(demo.upload(project, name, path.read_bytes()))
    task = demo.api("/projects/" + project + "/tasks", {"mode": "EXPLAIN", "requirement": "Read-only MCP report fixture", "criteria": ["Do not execute"]})
    run = demo.api("/tasks/" + task["id"] + "/runs", method="POST")
    # Explicit synthetic stored report tests transport/readback only. It claims no Maven success.
    report = {"runId": run["id"], "status": "CREATED", "summary": "Synthetic readback fixture; no execution",
              "steps": 0, "modelTokens": 0, "estimatedCostUsd": 0, "duration": "PT0S", "risk": "LOW",
              "plan": [], "verification": [{"name": "maven-fixture", "status": "NOT_RUN", "evidence": "/private/fixture-path"}],
              "trace": [], "taskMode": "EXPLAIN", "artifact": None, "groundingMetrics": {}}
    reports = args.agent_state_root / "reports"
    reports.mkdir(parents=True, exist_ok=True)
    (reports / (run["id"] + ".json")).write_text(json.dumps({"schemaVersion": 2, "writtenAt": "2026-10-28T00:00:00Z", "payload": report}))
    return {"project": project, "otherProject": other_project, "document": document,
            "foreign": foreign, "formats": formats, "run": run["id"], "code": code}


async def exercise(args, demo, fixture, mode):
    options = StdioServerParameters(command="java", args=["-jar", str(args.jar.resolve()), "--server", args.base,
                                                        "--project", fixture["project"]],
                                    env={**os.environ, "LEGACY_PILOT_MCP_TOKEN": demo.token})
    records = []
    async with Client(options, mode=mode, read_timeout_seconds=40) as client:
        listed = await client.list_tools()
        names = {tool.name for tool in listed.tools}
        assert names == {"project.info", "project.search_source", "project.read_source", "library.list_documents",
                         "library.search", "library.read_version", "verification.get_report"}, names
        assert client.protocol_version == "2025-06-18"
        await client.send_ping()

        async def call(name, arguments, error=False):
            result = await client.call_tool(name, arguments)
            assert bool(result.is_error) == error, (name, result)
            value = result.structured_content
            assert isinstance(value, dict)
            records.append({"tool": name, "arguments": arguments, "isError": result.is_error, "value": value})
            return value

        info = await call("project.info", {})
        assert info["projectId"] == fixture["project"] and "source" not in info
        found = await call("project.search_source", {"query": "daily limit"})
        match = next(item for item in found["results"] if item["path"] == "Policy.java")
        source = await call("project.read_source", {"revision": found["revision"], "path": match["path"],
                                                    "startLine": match["startLine"], "endLine": match["endLine"]})
        assert source["snippetSha256"] == digest(source["content"]) and "50000" in source["content"]
        assert match["excerptSha256"] == digest(match["excerpt"])
        fixture["code"].write_text("public class Policy { int dailyLimit = 99999; }\n")
        pinned = await call("project.read_source", {"revision": found["revision"], "path": match["path"],
                                                    "startLine": match["startLine"], "endLine": match["endLine"]})
        assert pinned["content"] == source["content"]
        # Restore fixture for the second client mode, without changing the captured revision.
        fixture["code"].write_text("public class Policy {\n  // daily limit in yuan\n  int dailyLimit = 50000;\n}\n")
        catalog = await call("library.list_documents", {})
        assert len(catalog["documents"]) == 3 and "sourceRoot" not in json.dumps(catalog)
        search = await call("library.search", {"query": "daily limit", "limit": 5})
        chunk = next(hit["chunk"] for hit in search["hits"] if hit["chunk"]["documentId"] == fixture["document"]["document"]["id"])
        assert chunk["sha256"] == digest(chunk["text"]) and "100000" in chunk["text"]
        original = await call("library.read_version", {"documentId": chunk["documentId"], "versionId": chunk["versionId"]})
        assert original["snippetSha256"] == digest(original["text"])
        assert original["textSha256"] == digest(original["text"])
        for item, locator in zip(fixture["formats"], ("Word", "PDF")):
            text = await call("library.read_version", {"documentId": item["document"]["id"], "versionId": item["version"]["id"]})
            assert locator in json.dumps(text["positions"], ensure_ascii=False)
            assert text["warnings"] and text["snippetSha256"] == digest(text["text"])
        verification = await call("verification.get_report", {"runId": fixture["run"]})
        assert verification["checks"] == [{"name": "maven-fixture", "status": "NOT_RUN"}]
        assert "evidence" not in json.dumps(verification) and "private" not in json.dumps(verification)
        await call("library.read_version", {"documentId": fixture["foreign"]["document"]["id"],
                                             "versionId": fixture["foreign"]["version"]["id"]}, error=True)
        await call("project.info", {"projectId": fixture["otherProject"]}, error=True)
        await call("project.read_source", {"revision": "0" * 40, "path": "Policy.java"}, error=True)
        if mode == "legacy":
            doc = demo.api("/projects/" + fixture["project"] + "/library/documents/" + chunk["documentId"])
            replacement = demo.upload(fixture["project"], "policy.md", "# 转账规范\n个人 daily limit 为 200000 元。\n".encode(), doc)
            historical = await call("library.read_version", {"documentId": chunk["documentId"], "versionId": chunk["versionId"]})
            assert "100000" in historical["text"] and historical["versionId"] != replacement["version"]["id"]
            current = demo.api("/projects/" + fixture["project"] + "/library/documents/" + chunk["documentId"])
            demo.api("/projects/" + fixture["project"] + "/library/documents/" + chunk["documentId"],
                     {"enabled": False, "expectedVersion": current["version"]}, method="PATCH", headers={"Idempotency-Key": uuid.uuid4().hex})
            await call("library.read_version", {"documentId": chunk["documentId"], "versionId": chunk["versionId"]}, error=True)
            settings = demo.api("/projects/" + fixture["project"] + "/library/settings")
            demo.api("/projects/" + fixture["project"] + "/library/settings", {"enabled": False, "expectedVersion": settings["version"]},
                     method="PATCH", headers={"Idempotency-Key": uuid.uuid4().hex})
            disabled = await call("library.list_documents", {})
            assert disabled["status"] == "DISABLED" and disabled["documents"] == []
            disabled = await call("library.search", {"query": "daily limit"})
            assert disabled["status"] == "DISABLED" and disabled["hits"] == []
        return {"mode": mode, "protocolVersion": client.protocol_version,
                "server": client.server_info.model_dump(mode="json"), "tools": sorted(names), "calls": records}


async def exercise_local(args):
    workspace = args.output / "local-workspace"
    workspace.mkdir(exist_ok=True)
    (workspace / "README.md").write_text("Legacy MCP compatibility fixture\n")
    options = StdioServerParameters(command="java", args=["-jar", str(args.jar.resolve()), str(workspace.resolve())],
        env={**os.environ, "LEGACY_PILOT_AGENT_STATE_ROOT": str((args.output / "local-agent-state").resolve())})
    async with Client(options, mode="auto", read_timeout_seconds=40) as client:
        names = sorted(tool.name for tool in (await client.list_tools()).tools)
        assert len(names) == 7 and "project.apply_patch" in names and "maven.run_tests" in names
        result = await client.call_tool("project.read_file", {"path": "README.md"})
        assert not result.is_error and "Legacy MCP compatibility fixture" in str(result.structured_content)
        return {"mode": "local-workspace-auto", "protocolVersion": client.protocol_version, "tools": names,
                "calls": [{"tool": "project.read_file", "isError": result.is_error, "value": result.structured_content}]}


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18084/api/v1")
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--agent-state-root", type=Path, required=True, help="Isolated test service state only")
    parser.add_argument("--formats-dir", type=Path, default=Path(__file__).resolve().parents[2] / "apps/server/target/library-format-fixtures")
    args = parser.parse_args()
    if not args.base.startswith("http://127.0.0.1:"):
        raise ValueError("This fixture-producing driver requires an isolated loopback demo service")
    args.output.mkdir(parents=True, exist_ok=True)
    demo = Demo(args.base)
    fixture = prepare(args, demo)
    results = []
    for mode in ("auto", "legacy"):
        results.append(await exercise(args, demo, fixture, mode))
    results.append(await exercise_local(args))
    result = {"date": "2026-10-28", "sdk": "official Python MCP SDK", "sdkVersion": importlib.metadata.version("mcp"),
              "mcpJarSha256": hashlib.sha256(args.jar.read_bytes()).hexdigest(), "passed": True,
              "scope": "Real service + executable JAR transport and evidence checks; no model invocation or new compilation",
              "verificationFixture": "Synthetic stored NOT_RUN report; positive/negative report scoping additionally covered by server tests",
              "sessions": results}
    target = args.output / "sdk-smoke.json"
    target.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    assert demo.token not in target.read_text()
    print("PASS:", len(results), "official SDK sessions;", sum(len(item["calls"]) for item in results), "tool calls")


if __name__ == "__main__":
    asyncio.run(main())
