package io.legacypilot.domain.project;

import java.time.Instant;
import java.util.Objects;

/** A stable workspace identity with an initial source baseline. */
public record Project(
    ProjectId id,
    RepositoryLocation source,
    String repositoryPath,
    GitRevision baseRevision,
    Instant registeredAt,
    WorkspaceMode workspaceMode) {

  public Project(
      ProjectId id,
      RepositoryLocation source,
      String repositoryPath,
      GitRevision baseRevision,
      Instant registeredAt) {
    this(id, source, repositoryPath, baseRevision, registeredAt, WorkspaceMode.ISOLATED);
  }

  public boolean direct() {
    return workspaceMode == WorkspaceMode.DIRECT;
  }

  public Project {
    workspaceMode = workspaceMode == null ? WorkspaceMode.ISOLATED : workspaceMode;
    Objects.requireNonNull(id, "id must not be null");
    Objects.requireNonNull(source, "source must not be null");
    Objects.requireNonNull(repositoryPath, "repositoryPath must not be null");
    Objects.requireNonNull(baseRevision, "baseRevision must not be null");
    Objects.requireNonNull(registeredAt, "registeredAt must not be null");
    if (repositoryPath.isBlank()) {
      throw new IllegalArgumentException("repositoryPath must not be blank");
    }
  }
}
