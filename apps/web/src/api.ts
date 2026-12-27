import type {
  ApiArtifact, ApiConversation, ApiConversationTurn, ProjectMemory, MemorySettings, MemorySnapshot,
  ApiCheckpoint,
  ApiProject,
  ApiReport,
  ApiRun,
  ApiRunEvent,
  ApiSourceSnippet,
  ApiTaskSummary,
  ApprovalContext,
  ConnectionSettings,
  ChangeReview,
  ChangeApplicationResult,
  RecoveryView,
  DemoSession,
  ProjectPreflight,
  TaskMode, LibrarySelection, LibrarySnapshot, LibraryDocument, LibraryVersion, LibrarySettings,
  LibraryJob, LibraryImportResult, LibraryImportPreview, LibraryBatchResult,
} from "./types";

export class ApiError extends Error {
  constructor(message: string, readonly status: number, readonly code?: string, readonly correlationId?: string) {
    super(message);
  }
}

export class LegacyPilotApi {
  private readonly eventCursors = new Map<string, number>();
  constructor(private readonly settings: ConnectionSettings) {}

  getDemoSession() { return this.request<DemoSession>("/api/v1/demo/session", {}, false, true); }
  listProjects() { return this.request<ApiProject[]>("/api/v1/projects"); }
  removeProject(projectId: string) {
    return this.request<void>(`/api/v1/projects/${encodeURIComponent(projectId)}`, { method: "DELETE" });
  }
  openDirectory(path: string) {
    return this.request<ApiProject>("/api/v1/projects/open-directory", { method: "POST", body: JSON.stringify({ path }) });
  }
  browseDirectories(path = "") {
    return this.request<{path: string; parent?: string; directories: Array<{name: string; path: string}>}>(`/api/v1/projects/directories?path=${encodeURIComponent(path)}`);
  }
  preflightProject(source: string, revision: string) {
    return this.request<ProjectPreflight>("/api/v1/projects/preflight", {
      method: "POST",
      body: JSON.stringify({ source, revision: revision || null }),
    });
  }
  preflightDirectory(directoryName: string, files: File[]) {
    const body = new FormData();
    body.append("directoryName", directoryName);
    for (const file of files) {
      const parts = file.webkitRelativePath.split("/").filter(Boolean);
      const relativePath = parts.length > 1 ? parts.slice(1).join("/") : file.name;
      body.append("paths", relativePath);
      body.append("files", file, file.name);
    }
    return this.request<ProjectPreflight>("/api/v1/projects/preflight-directory", {
      method: "POST",
      body,
    });
  }
  registerProject(source: string, revision: string) {
    return this.request<ApiProject>("/api/v1/projects", {
      method: "POST",
      body: JSON.stringify({ source, revision: revision || null }),
    });
  }
  listMemories(project: string, offset = 0) { return this.request<ProjectMemory[]>(`/api/v1/projects/${encodeURIComponent(project)}/memories?offset=${offset}&limit=100`); }
  memorySettings(project: string) { return this.request<MemorySettings>(`/api/v1/projects/${encodeURIComponent(project)}/memory-settings`); }
  updateMemorySettings(project: string, value: MemorySettings) { return this.request<MemorySettings>(`/api/v1/projects/${encodeURIComponent(project)}/memory-settings`, { method: "PATCH", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify(value) }); }
  saveMemory(project: string, value: Record<string, unknown>, id?: string, key = crypto.randomUUID()) {
    return this.request<ProjectMemory>(`/api/v1/projects/${encodeURIComponent(project)}/memories${id ? `/${encodeURIComponent(id)}` : ""}`, { method: id ? "PATCH" : "POST", headers: { "Idempotency-Key": key }, body: JSON.stringify(value) });
  }
  memoryAction(project: string, item: ProjectMemory, action: "confirm" | "reject" | "delete") {
    return this.request<ProjectMemory>(`/api/v1/projects/${encodeURIComponent(project)}/memories/${encodeURIComponent(item.id)}${action === "delete" ? `?expectedVersion=${item.version}` : `/${action}`}`, { method: action === "delete" ? "DELETE" : "POST", headers: { "Idempotency-Key": crypto.randomUUID() }, ...(action !== "delete" ? { body: JSON.stringify({ expectedVersion: item.version }) } : {}) });
  }
  memoryVersions(project: string, id: string) { return this.request<ProjectMemory[]>(`/api/v1/projects/${encodeURIComponent(project)}/memories/${encodeURIComponent(id)}/versions`); }
  memoryUsage(conversation: string, turn: string) { return this.request<MemorySnapshot>(`/api/v1/conversations/${encodeURIComponent(conversation)}/turns/${encodeURIComponent(turn)}/memory-usage`); }
  listLibraryDocuments(project: string, query = "") { return this.request<LibraryDocument[]>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents?query=${encodeURIComponent(query)}`); }
  getLibraryDocument(project: string, document: string) { return this.request<LibraryDocument>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document)}`); }
  librarySettings(project: string) { return this.request<LibrarySettings>(`/api/v1/projects/${encodeURIComponent(project)}/library/settings`); }
  updateLibrarySettings(project: string, settings: LibrarySettings, enabled: boolean) {
    return this.request<LibrarySettings>(`/api/v1/projects/${encodeURIComponent(project)}/library/settings`, { method: "PATCH", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify({ enabled, expectedVersion: settings.version }) });
  }
  uploadLibraryDocument(project: string, file: File, document?: LibraryDocument, key = crypto.randomUUID()) {
    const body = new FormData(); body.append("file", file);
    if (document) body.append("expectedVersion", String(document.version));
    return this.request<LibraryImportResult>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents${document ? `/${encodeURIComponent(document.id)}/versions` : ""}`, { method: "POST", headers: { "Idempotency-Key": key }, body });
  }
  updateLibraryDocument(project: string, document: LibraryDocument, values: {title?: string; tags?: string[]; enabled?: boolean}) {
    return this.request<LibraryDocument>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document.id)}`, { method: "PATCH", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify({ ...values, expectedVersion: document.version }) });
  }
  deleteLibraryDocument(project: string, document: LibraryDocument) {
    return this.request<LibraryDocument>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document.id)}?expectedVersion=${document.version}`, { method: "DELETE", headers: { "Idempotency-Key": crypto.randomUUID() } });
  }
  libraryVersions(project: string, document: string) { return this.request<LibraryVersion[]>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document)}/versions`); }
  libraryVersion(project: string, document: string, version: string) { return this.request<LibraryVersion>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document)}/versions/${encodeURIComponent(version)}`); }
  previewLibraryDirectory(project: string, path: string) { return this.request<LibraryImportPreview>(`/api/v1/projects/${encodeURIComponent(project)}/library/import-previews`, { method: "POST", body: JSON.stringify({ path }) }); }
  importLibraryCandidates(project: string, previewId: string, candidateIds: string[]) { return this.request<LibraryBatchResult[]>(`/api/v1/projects/${encodeURIComponent(project)}/library/imports`, { method: "POST", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify({ previewId, candidateIds }) }); }
  libraryJob(project: string, job: string) { return this.request<LibraryJob>(`/api/v1/projects/${encodeURIComponent(project)}/library/jobs/${encodeURIComponent(job)}`); }
  libraryJobs(project: string, document: string) { return this.request<LibraryJob[]>(`/api/v1/projects/${encodeURIComponent(project)}/library/jobs?documentId=${encodeURIComponent(document)}`); }
  refreshLibraryDocument(project: string, document: LibraryDocument) { return this.request<LibraryImportResult>(`/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document.id)}/refresh`, { method: "POST", headers: { "Idempotency-Key": crypto.randomUUID() }, body: JSON.stringify({ expectedVersion: document.version }) }); }
  retryLibraryJob(project: string, job: string) { return this.request<LibraryJob>(`/api/v1/projects/${encodeURIComponent(project)}/library/jobs/${encodeURIComponent(job)}/retry`, { method: "POST", headers: { "Idempotency-Key": crypto.randomUUID() } }); }
  async downloadLibraryOriginal(project: string, document: string, version: string): Promise<Blob> {
    const response = await fetch(`${this.settings.apiBaseUrl.replace(/\/$/, "")}/api/v1/projects/${encodeURIComponent(project)}/library/documents/${encodeURIComponent(document)}/versions/${encodeURIComponent(version)}/original`, { headers: this.settings.developerToken ? { Authorization: `Bearer ${this.settings.developerToken}` } : {} });
    if (!response.ok) { const error = await response.json().catch(() => ({})) as {detail?: string}; throw new ApiError(error.detail || `下载失败（HTTP ${response.status}）`, response.status); }
    return response.blob();
  }
  listConversations() { return this.request<ApiConversation[]>("/api/v1/conversations"); }
  createConversation(projectId?: string) {
    return this.request<ApiConversation>("/api/v1/conversations", { method: "POST", body: JSON.stringify({ projectId: projectId || null }) });
  }
  bindConversation(id: string, projectId: string) {
    return this.request<ApiConversation>(`/api/v1/conversations/${encodeURIComponent(id)}`, { method: "PATCH", body: JSON.stringify({ projectId }) });
  }
  listTurns(id: string, after = 0) {
    return this.request<ApiConversationTurn[]>(`/api/v1/conversations/${encodeURIComponent(id)}/turns?after=${after}&limit=200`);
  }
  libraryUsage(conversation: string, turn: string) { return this.request<LibrarySnapshot>(`/api/v1/conversations/${encodeURIComponent(conversation)}/turns/${encodeURIComponent(turn)}/library-usage`); }
  runLibraryUsage(run: string) { return this.request<LibrarySnapshot>(`/api/v1/runs/${encodeURIComponent(run)}/library-usage`); }
  sendTurn(id: string, content: string, preference: TaskMode | "AUTO" = "AUTO", key: string = crypto.randomUUID(), library?: LibrarySelection) {
    return this.request<ApiConversationTurn>(`/api/v1/conversations/${encodeURIComponent(id)}/turns`, {
      method: "POST", headers: { "Idempotency-Key": key }, body: JSON.stringify({ content, preference, ...(library ? { library } : {}) }),
    });
  }
  listTasks(projectId: string) { return this.request<ApiTaskSummary[]>(`/api/v1/projects/${encodeURIComponent(projectId)}/tasks`); }
  createTask(projectId: string, mode: TaskMode, requirement: string, conversationId?: string) {
    return this.request<ApiTaskSummary>(`/api/v1/projects/${encodeURIComponent(projectId)}/tasks`, {
      method: "POST",
      body: JSON.stringify({ mode, requirement, criteria: [], conversationId }),
    });
  }
  startRun(taskId: string) { return this.request<ApiRun>(`/api/v1/tasks/${encodeURIComponent(taskId)}/runs`, { method: "POST" }); }
  getRun(runId: string) { return this.request<ApiRun>(`/api/v1/runs/${encodeURIComponent(runId)}`); }
  executeRun(runId: string, version: number) { return this.runCommand(runId, "execute", version, `execute-${runId}`); }
  resumeRun(runId: string, version: number, actionDigest: string) {
    const key = `resume-${runId.slice(-32)}-${actionDigest.slice(0, 64)}`;
    return this.runCommand(runId, "resume", version, key);
  }
  retryRun(runId: string, version: number) { return this.runCommand(runId, "retry", version, `retry-${runId}-${version}`); }
  replanRun(runId: string, version: number) { return this.runCommand(runId, "replan", version, `replan-${runId}-${version}`); }
  cancelRun(runId: string, version: number, reason: string) {
    return this.request(`/api/v1/runs/${encodeURIComponent(runId)}/cancel`, {
      method: "POST",
      headers: { "If-Match": String(version) },
      body: JSON.stringify({ reason }),
    });
  }
  getCheckpoint(runId: string) { return this.request<ApiCheckpoint>(`/api/v1/runs/${encodeURIComponent(runId)}/execution`); }
  getReport(runId: string) { return this.request<ApiReport>(`/api/v1/runs/${encodeURIComponent(runId)}/report`); }
  getArtifact(runId: string) { return this.request<ApiArtifact>(`/api/v1/runs/${encodeURIComponent(runId)}/artifact`); }
  getSource(
    projectId: string,
    revision: string,
    path: string,
    startLine: number,
    endLine: number,
    contextLines = 5,
    fullFile = false,
  ) {
    const query = new URLSearchParams({
      revision,
      path,
      startLine: String(startLine),
      endLine: String(endLine),
      contextLines: String(contextLines),
      fullFile: String(fullFile),
    });
    return this.request<ApiSourceSnippet>(`/api/v1/projects/${encodeURIComponent(projectId)}/source?${query}`);
  }
  getApprovalContext(runId: string) { return this.request<ApprovalContext>(`/api/v1/runs/${encodeURIComponent(runId)}/approval-context`); }
  getChangeReview(runId: string) { return this.request<ChangeReview>(`/api/v1/runs/${encodeURIComponent(runId)}/change-review`); }
  applyChangeToSource(runId: string, targetPath: string) {
    return this.request<ChangeApplicationResult>(`/api/v1/runs/${encodeURIComponent(runId)}/apply-to-source`, {
      method: "POST",
      body: JSON.stringify({ targetPath: targetPath.trim() || null }),
    }, true);
  }
  getRecovery(runId: string) { return this.request<RecoveryView>(`/api/v1/runs/${encodeURIComponent(runId)}/recovery`); }
  watchRunEvents(
    runId: string,
    onEvent: (event: ApiRunEvent) => void,
    onConnection: (connected: boolean) => void,
  ) {
    const controller = new AbortController();
    let lastEventId = this.eventCursors.get(runId) ?? 0;
    void (async () => {
      while (!controller.signal.aborted) {
        try {
          const connectionCursor = lastEventId;
          const response = await fetch(
            `${this.settings.apiBaseUrl.replace(/\/$/, "")}/api/v1/runs/${encodeURIComponent(runId)}/events`,
            {
              headers: {
                Accept: "text/event-stream",
                ...(this.settings.developerToken ? { Authorization: `Bearer ${this.settings.developerToken}` } : {}),
                ...(lastEventId ? { "Last-Event-ID": String(lastEventId) } : {}),
              },
              signal: controller.signal,
            },
          );
          if (!response.ok || !response.body) throw new ApiError(`事件流不可用（HTTP ${response.status}）`, response.status);
          onConnection(true);
          const terminal = await consumeEventStream(response.body, (id, event) => {
            if (id <= lastEventId) return;
            lastEventId = id;
            this.eventCursors.set(runId, id);
            onEvent(event);
          }, controller.signal);
          if (terminal || controller.signal.aborted) return;
          if (lastEventId === connectionCursor) {
            const current = await this.getRun(runId);
            if (["SUCCEEDED", "FAILED", "CANCELLED"].includes(current.status)) return;
          }
          throw new Error("事件流意外关闭");
        } catch {
          if (controller.signal.aborted) return;
          onConnection(false);
          await abortableDelay(1500, controller.signal);
        }
      }
    })();
    return () => controller.abort();
  }
  approve(runId: string, version: number, context: ApprovalContext, approved: boolean, reason: string) {
    return this.request<{ runVersion: number }>(`/api/v1/runs/${encodeURIComponent(runId)}/approvals`, {
      method: "POST",
      body: JSON.stringify({
        expectedVersion: version,
        actionDigest: context.actionDigest,
        planDigest: context.planDigest,
        decision: approved ? "APPROVED" : "DENIED",
        scope: "ONCE",
        reason,
      }),
    }, true);
  }

  private runCommand(runId: string, operation: string, version: number, idempotencyKey: string) {
    return this.request(`/api/v1/runs/${encodeURIComponent(runId)}/${operation}`, {
      method: "POST",
      headers: { "Idempotency-Key": idempotencyKey, "If-Match": String(version) },
    });
  }

  private async request<T = unknown>(path: string, init: RequestInit = {}, approver = false, anonymous = false): Promise<T> {
    const token = anonymous ? "" : approver ? this.settings.approverToken : this.settings.developerToken;
    const response = await fetch(`${this.settings.apiBaseUrl.replace(/\/$/, "")}${path}`, {
      ...init,
      headers: {
        Accept: "application/json",
        ...(init.body && !(init.body instanceof FormData) ? { "Content-Type": "application/json" } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...init.headers,
      },
    });
    if (!response.ok) {
      const problem = await response.json().catch(() => ({})) as { detail?: string; code?: string; correlationId?: string };
      throw new ApiError(problem.detail || `API 请求失败（HTTP ${response.status}）`, response.status, problem.code, problem.correlationId);
    }
    if (response.status === 204 || response.headers.get("content-length") === "0") return undefined as T;
    return response.json() as Promise<T>;
  }
}

const TERMINAL_EVENT_STATUSES = new Set(["SUCCEEDED", "FAILED", "CANCELLED", "DENIED", "BUDGET_EXHAUSTED"]);

async function consumeEventStream(
  stream: ReadableStream<Uint8Array>,
  onEvent: (id: number, event: ApiRunEvent) => void,
  signal: AbortSignal,
) {
  const reader = stream.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let terminal = false;
  try {
    while (!signal.aborted) {
      const { done, value } = await reader.read();
      buffer += decoder.decode(value, { stream: !done });
      const frames = buffer.split(/\r?\n\r?\n/);
      buffer = frames.pop() ?? "";
      for (const frame of frames) {
        const id = Number(frame.match(/^id:\s*(\d+)\s*$/m)?.[1] ?? 0);
        const data = frame.split(/\r?\n/).filter((line) => line.startsWith("data:")).map((line) => line.slice(5).trimStart()).join("\n");
        if (!id || !data) continue;
        const event = JSON.parse(data) as ApiRunEvent;
        onEvent(id, event);
        terminal ||= TERMINAL_EVENT_STATUSES.has(event.status);
      }
      if (done || terminal) return terminal;
    }
  } finally {
    reader.releaseLock();
  }
  return terminal;
}

function abortableDelay(milliseconds: number, signal: AbortSignal) {
  return new Promise<void>((resolve) => {
    const timer = window.setTimeout(resolve, milliseconds);
    signal.addEventListener("abort", () => { window.clearTimeout(timer); resolve(); }, { once: true });
  });
}
