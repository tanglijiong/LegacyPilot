import { expect, test as base, type APIRequestContext, type Page } from "@playwright/test";
import AxeBuilder from "@axe-core/playwright";
import { mkdtemp, mkdir, readFile, realpath, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

const backend = "http://127.0.0.1:18080/api/v1";
type LibraryProject = { id: string; directory: string; materials: string; headers: { Authorization: string } };
const test = base.extend<{ libraryProject: LibraryProject }>({
  libraryProject: async ({ request }, use) => {
    const session = await (await request.get(`${backend}/demo/session`)).json();
    const headers = { Authorization: `Bearer ${session.developer.token}` };
    const root = await realpath(await mkdtemp(join(tmpdir(), "legacypilot-library-")));
    const directory = join(root, "workspace"); const materials = join(root, "materials");
    await mkdir(directory); await mkdir(materials);
    await writeFile(join(directory, "app.py"), "DAILY_LIMIT = 50000\n", "utf8");
    const response = await request.post(`${backend}/projects/open-directory`, { headers, data: { path: directory } });
    expect(response.ok()).toBeTruthy(); const project = await response.json();
    try { await use({ id: project.id, directory, materials, headers }); }
    finally {
      const tasks = await (await request.get(`${backend}/projects/${project.id}/tasks`, { headers })).json();
      for (const task of tasks) {
        const run = task.latestRun;
        if (run && !["SUCCEEDED", "FAILED", "CANCELLED"].includes(run.status)) {
          await request.post(`${backend}/runs/${run.id}/cancel`, { headers: { ...headers, "If-Match": String(run.version) }, data: { reason: "资料库浏览器回归清理" } });
        }
      }
      const removed = await request.delete(`${backend}/projects/${project.id}`, { headers });
      if (removed.ok()) await rm(root, { recursive: true, force: true });
    }
  },
});

async function openProject(page: Page, project: LibraryProject) {
  await page.goto("/");
  await expect(page.locator(".topbar")).toContainText("API 已连接");
  await page.getByRole("combobox", { name: "选择项目" }).selectOption(project.id);
  await expect(page.getByRole("combobox", { name: "选择项目" })).toHaveValue(project.id);
}
async function upload(page: Page, name: string, text: string) {
  await page.getByRole("button", { name: "项目资料", exact: true }).click();
  const panel = page.getByRole("dialog", { name: "项目资料", exact: true });
  await panel.locator('input[aria-label="上传项目资料"]').setInputFiles({ name, mimeType: "text/plain", buffer: Buffer.from(text) });
  const entry = panel.locator(".library-entry").filter({ hasText: name });
  await expect(entry).toContainText("可使用");
  return { panel, entry };
}
async function ask(page: Page, prompt: string) {
  await page.getByRole("textbox", { name: "继续对话" }).fill(prompt);
  await page.getByRole("button", { name: "发送追问" }).click();
}
async function taskList(request: APIRequestContext, project: LibraryProject) {
  return (await request.get(`${backend}/projects/${project.id}/tasks`, { headers: project.headers })).json();
}

test("项目资料上传、跨会话引用、版本替换与删除保留历史证据", async ({ page, request, libraryProject }) => {
  await openProject(page, libraryProject);
  let { panel, entry } = await upload(page, "E2ELIB转账规范.md", "# E2ELIB转账规范\n\n普通用户每日累计限额为50000元。\n");
  await expect(panel.getByLabel("资料版本原文")).toContainText("50000");
  const initialVersion = await panel.getByRole("combobox", { name: "资料版本" }).inputValue();
  await entry.click();
  await expect(panel.getByRole("combobox", { name: "资料版本" })).toHaveValue(initialVersion);
  await expect(panel.getByLabel("资料版本原文")).toContainText("50000");
  await panel.getByRole("button", { name: "关闭资料", exact: true }).focus();
  await page.keyboard.press("Shift+Tab");
  await expect(panel.getByRole("combobox", { name: "资料版本" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(panel.getByRole("button", { name: "关闭资料", exact: true })).toBeFocused();
  await page.screenshot({ path: "output/playwright/library-management.png", fullPage: true });
  const desktopViewport = page.viewportSize()!;
  await page.setViewportSize({ width: 390, height: 844 });
  const accessibility = await new AxeBuilder({ page }).include(".library-panel").analyze();
  expect(accessibility.violations.filter((item) => ["critical", "serious"].includes(item.impact ?? ""))).toEqual([]);
  await page.screenshot({ path: "output/playwright/library-management-mobile.png", fullPage: true });
  await page.setViewportSize(desktopViewport);
  await panel.getByRole("button", { name: "关闭资料", exact: true }).click();
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await ask(page, "E2ELIB普通用户每日累计限额是多少？");
  const citation = page.getByRole("button", { name: /查看资料 · E2ELIB转账规范/ });
  await expect(citation).toBeVisible(); await expect(page.locator(".chat-answer")).toContainText("50000");
  await citation.click();
  let evidence = page.getByRole("dialog", { name: "E2ELIB转账规范.md", exact: true });
  await expect(evidence.getByLabel("资料原文片段")).toContainText("50000");
  await evidence.getByRole("button", { name: "查看此版本全文" }).click();
  await expect(evidence.getByLabel("历史版本全文")).toContainText("50000");
  await evidence.getByRole("button", { name: "关闭资料证据" }).click();
  await page.getByRole("button", { name: "项目资料", exact: true }).click();
  panel = page.getByRole("dialog", { name: "项目资料", exact: true });
  entry = panel.locator(".library-entry").filter({ hasText: "E2ELIB转账规范.md" });
  await entry.click();
  await panel.getByLabel("上传资料新版本").setInputFiles({ name: "E2ELIB转账规范.md", mimeType: "text/plain", buffer: Buffer.from("# E2ELIB转账规范\n\n普通用户每日累计限额为70000元。\n") });
  await expect(panel.getByRole("combobox", { name: "资料版本" }).locator("option").filter({ hasText: "版本 2 · 可使用" })).toHaveCount(1);
  await panel.getByRole("button", { name: "关闭资料", exact: true }).click();
  await citation.click(); evidence = page.getByRole("dialog", { name: "E2ELIB转账规范.md", exact: true });
  await expect(evidence.getByLabel("资料原文片段")).toContainText("50000");
  await expect(evidence).toContainText("已有新版本");
  await evidence.getByRole("button", { name: "关闭资料证据" }).click();
  await page.getByRole("button", { name: "项目资料", exact: true }).click();
  panel = page.getByRole("dialog", { name: "项目资料", exact: true });
  await panel.locator(".library-entry").filter({ hasText: "E2ELIB转账规范.md" }).click();
  await panel.getByRole("button", { name: "停用资料", exact: true }).click();
  await expect(panel.locator(".library-entry")).toContainText("已停用");
  page.once("dialog", (dialog) => dialog.accept());
  await panel.getByRole("button", { name: "删除资料", exact: true }).click();
  await expect(panel.locator(".library-entry")).toHaveCount(0);
  await panel.getByRole("button", { name: "关闭资料", exact: true }).click();
  await citation.click(); evidence = page.getByRole("dialog", { name: "E2ELIB转账规范.md", exact: true });
  await expect(evidence).toContainText("当前已删除");
  await expect(evidence.getByLabel("资料原文片段")).toContainText("50000");
  await evidence.getByRole("button", { name: "关闭资料证据" }).click();
  await page.getByRole("button", { name: "新建对话", exact: true }).click();
  await page.getByRole("combobox", { name: "本轮项目资料" }).selectOption("OFF");
  await ask(page, "E2ELIB普通用户每日累计限额是多少？");
  await expect(page.locator(".chat-answer")).toBeVisible();
  await expect(page.getByRole("button", { name: /查看资料 ·/ })).toHaveCount(0);
  expect(await taskList(request, libraryProject)).toHaveLength(0);
  await page.screenshot({ path: "output/playwright/library-history.png", fullPage: true });
});

test("目录资料先预览勾选且不改变来源文件，每轮限定选择可查看使用记录", async ({ page, libraryProject }) => {
  await writeFile(join(libraryProject.materials, "E2ELIB接口.txt"), "E2ELIB接口错误码为 DAILY_LIMIT_EXCEEDED。\n", "utf8");
  await writeFile(join(libraryProject.materials, "unsupported.doc"), "not a pdf", "utf8");
  await openProject(page, libraryProject);
  await page.getByRole("button", { name: "项目资料", exact: true }).click();
  const panel = page.getByRole("dialog", { name: "项目资料", exact: true });
  await panel.getByText("从后端目录添加", { exact: true }).click();
  await panel.getByRole("textbox", { name: "资料来源目录" }).fill(libraryProject.materials);
  await panel.getByRole("button", { name: "预览目录资料", exact: true }).click();
  await expect(panel.getByRole("checkbox", { name: "导入 E2ELIB接口.txt" })).not.toBeChecked();
  await expect(panel.getByRole("checkbox", { name: "导入 unsupported.doc" })).toBeDisabled();
  await panel.getByRole("checkbox", { name: "导入 E2ELIB接口.txt" }).check();
  await panel.getByRole("button", { name: "导入所选 1 份资料" }).click();
  await expect(panel.locator(".library-entry")).toContainText("可使用");
  await panel.getByRole("button", { name: "关闭资料", exact: true }).click();
  await page.getByRole("combobox", { name: "本轮项目资料" }).selectOption("SELECTED");
  await expect(page.getByRole("button", { name: "发送追问" })).toBeDisabled();
  await page.getByRole("checkbox", { name: "E2ELIB接口.txt", exact: true }).check();
  await ask(page, "E2ELIB接口错误码是什么？");
  await expect(page.locator(".chat-answer")).toContainText("DAILY_LIMIT_EXCEEDED");
  await page.getByRole("button", { name: /项目资料 · 已送入/ }).click();
  await expect(page.locator(".library-reference")).toContainText("DAILY_LIMIT_EXCEEDED");
  await expect(page.getByRole("combobox", { name: "本轮项目资料" })).toHaveValue("AUTO");
  expect(await readFile(join(libraryProject.materials, "E2ELIB接口.txt"), "utf8")).toBe("E2ELIB接口错误码为 DAILY_LIMIT_EXCEEDED。\n");
  expect(await readFile(join(libraryProject.materials, "unsupported.doc"), "utf8")).toBe("not a pdf");
  await page.screenshot({ path: "output/playwright/library-directory.png", fullPage: true });
});

test("修改任务保留首次固定的资料版本与独立审批", async ({ page, request, libraryProject }) => {
  await openProject(page, libraryProject);
  const { panel } = await upload(page, "E2ELIB限额规范.txt", "E2ELIB每日累计限额为70000元。\n");
  await panel.getByRole("button", { name: "关闭资料", exact: true }).click();
  await page.getByRole("combobox", { name: "本轮项目资料" }).selectOption("SELECTED");
  await page.getByRole("checkbox", { name: "E2ELIB限额规范.txt", exact: true }).check();
  await ask(page, "[E2ELIB_CHANGE] 根据E2ELIB规范执行修改 app.py，每日累计限额70000元。");
  await expect(page.locator(".task-header .eyebrow-row")).toContainText("WAITING_FOR_APPROVAL");
  await page.getByRole("button", { name: "查看任务固定资料依据" }).click();
  await expect(page.locator(".library-usage").filter({ hasText: "任务使用首次规划前固定的资料" })).toContainText("70000");
  const [task] = await taskList(request, libraryProject);
  const first = await (await request.get(`${backend}/runs/${task.latestRun.id}/library-usage`, { headers: libraryProject.headers })).json();
  await page.getByRole("button", { name: "项目资料", exact: true }).click();
  const management = page.getByRole("dialog", { name: "项目资料", exact: true });
  await management.locator(".library-entry").click();
  page.once("dialog", (dialog) => dialog.accept());
  await management.getByRole("button", { name: "删除资料", exact: true }).click();
  await management.getByRole("button", { name: "关闭资料", exact: true }).click();
  const after = await (await request.get(`${backend}/runs/${task.latestRun.id}/library-usage`, { headers: libraryProject.headers })).json();
  expect(after.digest).toBe(first.digest);
  expect(after.chunks).toEqual(first.chunks);
  await expect(page.locator(".task-header .eyebrow-row")).toContainText("WAITING_FOR_APPROVAL");
  await page.screenshot({ path: "output/playwright/library-task-snapshot.png", fullPage: true });
});
