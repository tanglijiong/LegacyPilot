package io.legacypilot.application.service;

import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.application.port.IdGenerator;
import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.application.port.TaskRepository;
import io.legacypilot.application.port.TaskRunRepository;
import io.legacypilot.application.port.WorkspaceService;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.RunStatus;
import io.legacypilot.domain.run.TaskRun;
import io.legacypilot.domain.task.TaskId;
import java.time.Clock;
import java.util.Objects;

public final class StartRunUseCase {

  private final ProjectRepository projects;

  private final TaskRepository tasks;

  private final TaskRunRepository runs;

  private final WorkspaceService workspaces;

  private final IdGenerator ids;

  private final Clock clock;

  private io.legacypilot.application.port.ConversationRegistry conversations;

  public StartRunUseCase withConversations(
      io.legacypilot.application.port.ConversationRegistry registry) {
    this.conversations = registry;
    return this;
  }

  public StartRunUseCase(
      ProjectRepository projects,
      TaskRepository tasks,
      TaskRunRepository runs,
      WorkspaceService workspaces,
      IdGenerator ids,
      Clock clock) {
    this.projects = Objects.requireNonNull(projects);
    this.tasks = Objects.requireNonNull(tasks);
    this.runs = Objects.requireNonNull(runs);
    this.workspaces = Objects.requireNonNull(workspaces);
    this.ids = Objects.requireNonNull(ids);
    this.clock = Objects.requireNonNull(clock);
  }

  public TaskRun start(String taskIdValue) {
    var taskId = new TaskId(taskIdValue);
    var task =
        tasks
            .findById(taskId)
            .orElseThrow(() -> new ResourceNotFoundException("Task", taskIdValue));
    var project =
        projects
            .findById(task.projectId())
            .orElseThrow(() -> new ResourceNotFoundException("Project", task.projectId().value()));
    io.legacypilot.domain.run.TaskRun run;
    if (conversations != null) {
      conversations.ensure(
          task.conversationId(), task.projectId().value(), task.requirement().text());
      run =
          projects.withWorkspaceSlot(
              project,
              () ->
                  conversations.withExecutionSlot(
                      task.conversationId(), null, () -> prepareRecord(taskId)));
    } else {
      run = projects.withWorkspaceSlot(project, () -> prepareRecord(taskId));
    }
    return prepareWorkspace(project, run);
  }

  private TaskRun prepareRecord(TaskId taskId) {
    var run = runs.add(TaskRun.create(new RunId(ids.next("run")), taskId, clock.instant()));
    return runs.update(
        run.transitionTo(RunStatus.PREPARING_WORKSPACE, clock.instant(), "run started"));
  }

  /** Reuses a durable run id when a process died while preparing its workspace. */
  public TaskRun resumePreparation(String runId) {
    var run =
        runs.findById(new RunId(runId))
            .orElseThrow(() -> new ResourceNotFoundException("Run", runId));
    if (run.status() != RunStatus.PREPARING_WORKSPACE) {
      return run;
    }
    var task = tasks.findById(run.taskId()).orElseThrow();
    var project = projects.findById(task.projectId()).orElseThrow();
    return prepareWorkspace(project, run);
  }

  private TaskRun prepareWorkspace(io.legacypilot.domain.project.Project project, TaskRun run) {
    try {
      var workspace = workspaces.create(project, run.id());
      return runs.update(run.workspaceReady(workspace.id(), clock.instant()));
    } catch (RuntimeException exception) {
      runs.update(run.transitionTo(RunStatus.FAILED, clock.instant(), exception.getMessage()));
      throw exception;
    }
  }
}
