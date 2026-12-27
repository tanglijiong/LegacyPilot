import { expect, test } from "@playwright/test";

test("无项目普通聊天不创建任务，刷新保留消息", async ({ page, request }) => {
  const session = await (await request.get("http://127.0.0.1:18080/api/v1/demo/session")).json();
  const auth = { Authorization: `Bearer ${session.developer.token}` };
  const before = await (await request.get(`http://127.0.0.1:18080/api/v1/projects/${session.project.id}/tasks`, { headers: auth })).json();
  await page.goto("/");
  await expect(page.locator(".topbar")).toContainText("API 已连接");
  await page.getByRole("combobox", { name: "选择项目" }).selectOption("");
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await page.getByRole("textbox", { name: "继续对话" }).fill("你好");
  await page.getByRole("button", { name: "发送追问" }).click();
  await expect(page.getByText("可以，我们继续讨论这个方案。", { exact: true })).toBeVisible();
  await expect(page.getByRole("textbox", { name: "继续对话" })).toBeEnabled();
  await page.reload();
  await expect(page.locator(".conversation-user p")).toHaveText(["你好"]);
  await expect(page.getByRole("combobox", { name: "选择项目" })).toHaveValue("");
  const after = await (await request.get(`http://127.0.0.1:18080/api/v1/projects/${session.project.id}/tasks`, { headers: auth })).json();
  expect(after.length).toBe(before.length);
});

test("项目自然问答提供证据，讨论方案不误执行", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator(".topbar")).toContainText("API 已连接");
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await page.getByRole("textbox", { name: "继续对话" }).fill("TransferService 是做什么的？");
  await page.getByRole("button", { name: "发送追问" }).click();
  await expect(page.getByText("转账写入集中在 TransferService，并直接调用仓储保存。", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: /查看证据/ }).first().click();
  await expect(page.getByText("源码事实已与 Agent 证据核对")).toBeVisible();
  await page.getByRole("button", { name: "关闭源码证据" }).click();
  await page.getByRole("textbox", { name: "继续对话" }).fill("这个优化方案可行吗？");
  await page.getByRole("button", { name: "发送追问" }).click();
  await expect(page.getByText("可以，我们继续讨论这个方案。", { exact: true })).toBeVisible();
  await expect(page.locator(".execution-details")).toHaveCount(0);
  await page.screenshot({ path: "output/playwright/natural-conversation.png", fullPage: true });
});

test("审批中继续聊天不创建第二个任务", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator(".topbar")).toContainText("API 已连接");
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await page.getByRole("button", { name: "高级任务", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "新建任务" });
  await dialog.getByRole("button", { name: /修改代码/ }).click();
  await dialog.getByRole("textbox", { name: "任务描述" }).fill("[INTERVIEW_DEMO_CHANGE] 执行修改");
  await dialog.getByRole("button", { name: "创建并运行" }).click();
  await expect(page.locator(".task-header .eyebrow-row")).toContainText("WAITING_FOR_APPROVAL");
  await page.getByRole("textbox", { name: "继续对话" }).fill("谢谢");
  await page.getByRole("button", { name: "发送追问" }).click();
  await expect(page.getByText("可以，我们继续讨论这个方案。", { exact: true })).toBeVisible();
  await expect(page.locator(".task-header .eyebrow-row")).toContainText("WAITING_FOR_APPROVAL");
  await expect(page.locator(".execution-details")).toHaveCount(1);
});


test("重新打开完成任务后事件流不会反复重连", async ({ page }) => {
  await page.goto("/");
  await expect(page.locator(".topbar")).toContainText("API 已连接");
  await page.getByRole("button", { name: "新建任务" }).click();
  const dialog = page.getByRole("dialog", { name: "新建任务" });
  await dialog.getByRole("button", { name: /分析需求/ }).click();
  const prompt = "E2E已完成事件流游标检查";
  await dialog.getByRole("textbox", { name: "任务描述" }).fill(prompt);
  await dialog.getByRole("button", { name: "创建并运行" }).click();
  await expect(page.locator(".run-event-list")).toContainText("Run completed with SUCCEEDED");
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await expect(page.getByRole("heading", { name: "新对话", exact: true })).toBeVisible();
  let streams = 0;
  page.on("request", (request) => { if (request.url().includes("/events")) streams += 1; });
  await page.getByRole("navigation", { name: "对话列表" }).getByRole("button", { name: new RegExp(prompt) }).click();
  await expect(page.getByRole("heading", { level: 1, name: prompt })).toBeVisible();
  // Observe longer than two reconnect intervals to detect an empty-stream retry loop.
  await page.waitForTimeout(3500);
  expect(streams).toBeGreaterThanOrEqual(1);
  expect(streams).toBeLessThanOrEqual(2);
});
