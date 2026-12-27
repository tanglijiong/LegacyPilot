package io.legacypilot.application.service;

import io.legacypilot.application.port.IdGenerator;
import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.application.port.WorkspaceService;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.project.RepositoryLocation;
import java.time.Clock;
import java.util.Objects;

public final class RegisterProjectUseCase {

  private final ProjectRepository projects;
  private final WorkspaceService workspaces;
  private final IdGenerator ids;
  private final Clock clock;

  public RegisterProjectUseCase(
      ProjectRepository projects, WorkspaceService workspaces, IdGenerator ids, Clock clock) {
    this.projects = Objects.requireNonNull(projects);
    this.workspaces = Objects.requireNonNull(workspaces);
    this.ids = Objects.requireNonNull(ids);
    this.clock = Objects.requireNonNull(clock);
  }

  public synchronized Project openDirectory(String path) {
    var inspection = workspaces.openDirectory(path);
    var existing =
        projects.findAll().stream()
            .filter(Project::direct)
            .filter(p -> p.source().value().equals(inspection.source()))
            .findFirst();
    if (existing.isPresent()) {
      return existing.orElseThrow();
    }
    var project =
        new Project(
            new ProjectId(ids.next("project")),
            new RepositoryLocation(inspection.source()),
            inspection.repositoryPath(),
            inspection.revision(),
            clock.instant(),
            io.legacypilot.domain.project.WorkspaceMode.DIRECT);
    try {
      projects.add(project);
    } catch (IllegalStateException exception) {
      return projects.findAll().stream()
          .filter(Project::direct)
          .filter(p -> p.source().equals(project.source()))
          .findFirst()
          .orElseThrow(() -> exception);
    }
    return project;
  }

  public Project register(String source, String requestedRevision) {
    var location = new RepositoryLocation(source);
    var registered = workspaces.register(location, requestedRevision);
    var existing =
        projects.findAll().stream()
            .filter(project -> !project.direct())
            .filter(project -> project.repositoryPath().equals(registered.repositoryPath()))
            .filter(project -> project.baseRevision().equals(registered.revision()))
            .findFirst();
    if (existing.isPresent()) {
      return existing.orElseThrow();
    }
    var project =
        new Project(
            new ProjectId(ids.next("project")),
            location,
            registered.repositoryPath(),
            registered.revision(),
            clock.instant());
    projects.add(project);
    return project;
  }
}
