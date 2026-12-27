package io.legacypilot.runtime;

import io.legacypilot.analysis.java.ProjectIndex;
import io.legacypilot.context.ContextRequest;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.Snapshot;
import io.legacypilot.domain.task.TaskMode;
import java.nio.file.Path;
import java.util.Objects;

public record AgentRunRequest(
    String runId,
    String requirement,
    TaskMode mode,
    Path workspace,
    ProjectIndex projectIndex,
    ContextRequest contextRequest,
    RuntimeBudget budget,
    String model,
    Path baselineRepository,
    Snapshot librarySnapshot,
    boolean librarySnapshotRequired) {

  public AgentRunRequest(
      String runId,
      String requirement,
      TaskMode mode,
      Path workspace,
      ProjectIndex projectIndex,
      ContextRequest contextRequest,
      RuntimeBudget budget,
      String model,
      Path baselineRepository,
      Snapshot librarySnapshot) {
    this(
        runId,
        requirement,
        mode,
        workspace,
        projectIndex,
        contextRequest,
        budget,
        model,
        baselineRepository,
        librarySnapshot,
        librarySnapshot != null);
  }

  /** Existing integrations do not implicitly enable project materials. */
  public AgentRunRequest(
      String runId,
      String requirement,
      TaskMode mode,
      Path workspace,
      ProjectIndex projectIndex,
      ContextRequest contextRequest,
      RuntimeBudget budget,
      String model,
      Path baselineRepository) {
    this(
        runId,
        requirement,
        mode,
        workspace,
        projectIndex,
        contextRequest,
        budget,
        model,
        baselineRepository,
        null);
  }

  public AgentRunRequest(
      String runId,
      String requirement,
      TaskMode mode,
      Path workspace,
      ProjectIndex projectIndex,
      ContextRequest contextRequest,
      RuntimeBudget budget,
      String model) {
    this(runId, requirement, mode, workspace, projectIndex, contextRequest, budget, model, null);
  }

  public AgentRunRequest(
      String runId,
      String requirement,
      Path workspace,
      ProjectIndex projectIndex,
      ContextRequest contextRequest,
      RuntimeBudget budget,
      String model) {
    this(
        runId,
        requirement,
        TaskMode.CHANGE,
        workspace,
        projectIndex,
        contextRequest,
        budget,
        model,
        null);
  }

  public AgentRunRequest {
    Objects.requireNonNull(runId);
    Objects.requireNonNull(requirement);
    mode = mode == null ? TaskMode.CHANGE : mode;
    workspace = Objects.requireNonNull(workspace).toAbsolutePath().normalize();
    Objects.requireNonNull(projectIndex);
    Objects.requireNonNull(contextRequest);
    Objects.requireNonNull(budget);
    Objects.requireNonNull(model);
    if (librarySnapshotRequired && librarySnapshot == null) {
      throw new IllegalStateException("required project materials snapshot is missing");
    }
    librarySnapshotRequired = librarySnapshotRequired || librarySnapshot != null;
    if (librarySnapshot != null) {
      ProjectLibrary.validateSnapshot(librarySnapshot);
      if (!"RUN".equals(librarySnapshot.ownerType()) || !runId.equals(librarySnapshot.ownerId())) {
        throw new IllegalArgumentException("library snapshot is not bound to this run");
      }
    }
    if (runId.isBlank() || requirement.isBlank() || model.isBlank()) {
      throw new IllegalArgumentException("agent run request is invalid");
    }
  }
}
