import { createServer } from "node:http";

const failedRequirements = new Set();
let verificationRecoveryState = "INITIAL";
const transferServicePath = "src/main/java/io/legacypilot/samples/banking/TransferService.java";
const transferServiceSha256 = "4650c5cda8fcd8a061cd5a8c4614220741a9ddf551459f08ecc3a903c5386b15";
const interviewDemoReplacement = `package io.legacypilot.samples.banking;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Baseline transfer service. Candidate changes must pass governed review and verification. */
@Service
public final class TransferService {
  private final TransferRepository repository;
  private final AccountRepository accounts;
  private final CustomerRepository customers;
  private final Clock clock;

  public TransferService(
      TransferRepository repository,
      AccountRepository accounts,
      CustomerRepository customers,
      Clock clock) {
    this.repository = Objects.requireNonNull(repository);
    this.accounts = Objects.requireNonNull(accounts);
    this.customers = Objects.requireNonNull(customers);
    this.clock = Objects.requireNonNull(clock);
  }

  public TransferRecord transfer(String accountId, BigDecimal amount) {
    var transfer =
        new TransferRecord(UUID.randomUUID().toString(), accountId, amount, clock.instant());
    repository.save(transfer);
    return transfer;
  }

  public java.util.List<TransferRecord> history(
      String accountId, Instant fromInclusive, Instant toExclusive) {
    return repository.findByAccountIdAndOccurredAtBetween(accountId, fromInclusive, toExclusive);
  }
}
`;
const invalidVerificationReplacement = interviewDemoReplacement.replace(
  "repository.save(transfer);", "repository.missingSave(transfer);",
);
const invalidVerificationSha256 = "252534414081d5a47adefdc4d7317dc63375b4e155d0866a3fd082aaa45f1861";
function completion(content) {
  return JSON.stringify({
    choices: [{ message: { role: "assistant", content: JSON.stringify(content) } }],
    usage: { prompt_tokens: 120, completion_tokens: 80 },
  });
}

function plan(mode) {
  return {
    version: 1,
    steps: mode === "CHANGE" ? ["准备受治理变更", "等待独立审批", "执行验证"] : ["定位入口", "追踪调用", "提交源码依据结论"],
    affectedFiles: ["src/main/java/io/legacypilot/samples/banking/TransferService.java"],
    risk: mode === "CHANGE" ? "MEDIUM" : "LOW",
    rationale: mode === "CHANGE" ? "通过审批边界验证真实变更工作流。" : "从固定 revision 的转账服务提取可复核事实。",
  };
}

function readOnlyResult(mode) {
  const sectionNames = mode === "ANALYZE"
    ? ["entryPoints", "callPaths", "affectedComponents", "businessRules", "dataOperations", "risks", "recommendedTests"]
    : ["actors", "triggers", "mainFlow", "decisionRules", "stateChanges", "dataChanges", "exceptionFlows", "glossary"];
  const claims = sectionNames.map((name) => `${name}: TransferService.transfer 创建并保存转账记录。`);
  return {
    type: "SUBMIT_RESULT",
    reason: "调查完成，提交固定 revision 的结构化结果。",
    input: {
      summary: mode === "ANALYZE" ? "转账写入集中在 TransferService，并直接调用仓储保存。" : "转账服务创建包含账户、金额和时间的记录后交给仓储保存。",
      sections: Object.fromEntries(sectionNames.map((name, index) => [name, [{
        claim: claims[index],
        symbol: "io.legacypilot.samples.banking.TransferService",
      }]])),
      unknowns: ["测试样例未定义生产持久化行为。"],
    },
  };
}

function conversationAction(payload, prompt) {
  const system = payload.messages?.[0]?.content ?? "";
  const current = prompt.split("CURRENT USER MESSAGE:\n").at(-1).split("\nPinned source excerpts:")[0];
  if (system.includes("You route ONE")) {
    const libraryQuestion = /E2ELIB/.test(current);
    const kind = /模糊/.test(current) ? "CLARIFY"
      : /执行修改|按.*方案修改/.test(current) ? "TASK"
      : /TransferService|app.py|边界条件|源代码/.test(current) ? "PROJECT_QA" : "CHAT";
    return { kind, taskMode: kind === "TASK" ? "CHANGE" : "", reason: "识别当前用户请求",
      question: kind === "CLARIFY" ? "请说明需要修改的文件。" : "", requirement: kind === "TASK" ? current : "",
      materials: libraryQuestion ? kind === "PROJECT_QA" ? "BOTH" : "DOCUMENT" : kind === "CHAT" ? "NONE" : "SOURCE" };
  }
  if (system.includes("Return JSON answer") || system.includes("Return JSON answer and sourceIds")) {
    if (prompt.includes("PROJECT DOCUMENT EVIDENCE")) {
      const documentJson = prompt.split("PROJECT DOCUMENT EVIDENCE").at(-1).split("\n").slice(1).join("\n").split("\nPinned source excerpts:")[0];
      try {
        const chunks = JSON.parse(documentJson);
        const schema = JSON.parse(system.split("Return JSON matching this schema: ").at(-1));
        const allowed = schema.properties.sourceIds.items.enum ?? [];
        const selected = chunks.filter((chunk) => allowed.includes(chunk.id));
        if (selected.length) return { answer: `项目资料记载：${selected[0].text}`, sourceIds: selected.map((chunk) => chunk.id).slice(0, 2) };
      } catch { /* Preserve normal responses when no complete document evidence was supplied. */ }
    }
    const source = prompt.includes("Pinned source excerpts:");
    return { answer: source ? "转账写入集中在 TransferService，并直接调用仓储保存。" : "可以，我们继续讨论这个方案。", sourceIds: source ? ["source-1"] : [] };
  }
  return null;
}

function action(prompt) {
  const mode = prompt.match(/Task mode: (EXPLAIN|ANALYZE|CHANGE)/)?.[1] ?? "ANALYZE";
  if (prompt.includes("[E2ELIB_CHANGE]")) {
    if (!prompt.includes("Plan:")) return { version: 1, steps: ["按固定项目资料核对目录参数", "等待独立审批"], affectedFiles: ["app.py"], risk: "LOW", rationale: "在专用无 Git 目录验证项目资料任务依据。" };
    return { type: "TOOL", tool: "create_patch", reason: "按固定资料准备变更并等待独立审批。", input: { path: "app.py", replacement: "DAILY_LIMIT = 70000\n" } };
  }
  if (!prompt.includes("Plan:")) return plan(mode);
  if (mode !== "CHANGE") {
    return readOnlyResult(mode);
  }
  if (prompt.includes("[E2E_VERIFY_FAIL_ONCE]")) {
    if (verificationRecoveryState === "INITIAL") {
      verificationRecoveryState = "VERIFICATION_FAILED";
      return {
        type: "TOOL",
        tool: "apply_patch",
        reason: "先注入无法编译的受治理变更，用真实 Maven 门禁证明验证失败可恢复。",
        input: {
          path: transferServicePath,
          expectedSha256: transferServiceSha256,
          replacement: invalidVerificationReplacement,
        },
      };
    }
    if (verificationRecoveryState === "INVALID_WRITTEN") {
      verificationRecoveryState = "VERIFICATION_FAILED";
      return { type: "VERIFY", reason: "执行真实 Maven 门禁并记录预期的编译失败。" };
    }
    if (verificationRecoveryState === "VERIFICATION_FAILED") {
      verificationRecoveryState = "REPAIRED";
      return {
        type: "TOOL",
        tool: "apply_patch",
        reason: "重新规划后修复编译错误，并要求新的独立审批。",
        input: {
          path: transferServicePath,
          expectedSha256: invalidVerificationSha256,
          replacement: interviewDemoReplacement,
        },
      };
    }
    return { type: "VERIFY", reason: "修复已完成，重新运行真实 Maven 门禁。" };
  }
  if (prompt.includes("[INTERVIEW_DEMO_CHANGE]") && prompt.includes("bytesWritten")) {
    return { type: "VERIFY", reason: "受治理写入已完成，执行编译、测试和静态检查。" };
  }
  if (prompt.includes("[INTERVIEW_DEMO_CHANGE]")) {
    return {
      type: "TOOL",
      tool: "apply_patch",
      reason: "候选演练通过可见差异验证 digest 绑定、独立审批和验证闭环。",
      input: {
        path: transferServicePath,
        expectedSha256: transferServiceSha256,
        replacement: interviewDemoReplacement,
      },
    };
  }
  return {
    type: "TOOL",
    tool: "apply_patch",
    reason: "E2E 变更必须经过独立审批。",
    input: {
      path: transferServicePath,
      expectedSha256: "0000000000000000000000000000000000000000000000000000000000000000",
      replacement: interviewDemoReplacement,
    },
  };
}

createServer((request, response) => {
  if (request.url === "/health") {
    response.writeHead(200, { "Content-Type": "text/plain" });
    response.end("ok");
    return;
  }
  if (request.method !== "POST" || request.url !== "/v1/chat/completions") {
    response.writeHead(404).end();
    return;
  }
  let body = "";
  request.on("data", (chunk) => { body += chunk; });
  request.on("end", () => {
    const payload = JSON.parse(body);
    const prompt = payload.messages?.at(-1)?.content ?? "";
    const requirement = prompt.match(/Requirement(?::|:\n)\s*([^\n]+)/)?.[1] ?? prompt;
    if (prompt.includes("[E2E_FAIL_ONCE]") && !failedRequirements.has(requirement)) {
      failedRequirements.add(requirement);
      response.writeHead(400, { "Content-Type": "application/json" });
      response.end('{"error":"deterministic E2E model failure"}');
      return;
    }
    const delay = prompt.includes("[E2E_SLOW] 取消安全点") ? 4_000 : prompt.includes("[E2E_SLOW]") ? 1_500 : 0;
    setTimeout(() => {
      response.writeHead(200, { "Content-Type": "application/json" });
      let result = conversationAction(payload, prompt) ?? action(prompt);
      // Match the registered create/apply contract; the server prepares the digest-bound apply action.
      if (result.type === "TOOL" && result.tool === "apply_patch") {
        result = { ...result, tool: "create_patch", input: { path: result.input.path, replacement: result.input.replacement } };
      }
      response.end(completion(result));
    }, delay);
  });
}).listen(12435, "127.0.0.1");
