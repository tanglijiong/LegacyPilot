package io.legacypilot.application.port;

import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.RepositoryLocation;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.WorkspaceId;
import java.util.List;

public interface WorkspaceService {
  RepositoryInspection inspect(RepositoryLocation location, String requestedRevision);

  RepositoryInspection inspectDirectory(String directoryName, List<DirectorySnapshotFile> files);

  RegisteredRepository register(RepositoryLocation location, String requestedRevision);

  default RepositoryInspection openDirectory(String path) {
    throw new UnsupportedOperationException("Direct directory workspaces are unavailable");
  }

  default Project snapshot(Project project) {
    return project;
  }

  default Project sourceAtRevision(Project project, String revision) {
    return project;
  }

  default Project baseline(Project project, RunId runId) {
    return project;
  }

  default void recordOutcome(Project project, RunId runId) {}

  default Project outcome(Project project, RunId runId) {
    return project;
  }

  default String reviewPath(Project project, RunId runId, WorkspaceDescriptor descriptor) {
    return descriptor.path();
  }

  WorkspaceDescriptor create(Project project, RunId runId);

  WorkspaceDescriptor open(Project project, RunId runId, WorkspaceId workspaceId);

  void cleanup(Project project, RunId runId, WorkspaceId workspaceId);
}
