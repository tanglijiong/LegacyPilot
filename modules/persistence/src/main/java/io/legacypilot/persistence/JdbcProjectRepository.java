package io.legacypilot.persistence;

import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.domain.project.GitRevision;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.project.RepositoryLocation;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcProjectRepository implements ProjectRepository {

  private final JdbcClient jdbc;

  private final org.springframework.transaction.support.TransactionTemplate transactions;

  public JdbcProjectRepository(JdbcClient jdbc) {
    this(jdbc, null);
  }

  public JdbcProjectRepository(
      JdbcClient jdbc, org.springframework.transaction.support.TransactionTemplate transactions) {
    this.jdbc = jdbc;
    this.transactions = transactions;
  }

  @Override
  public <T> T withWorkspaceSlot(Project project, java.util.function.Supplier<T> action) {
    return withWorkspaceSlot(project, null, action);
  }

  @Override
  public <T> T withWorkspaceSlot(
      Project project, String excludedRun, java.util.function.Supplier<T> action) {
    if (!project.direct()) {
      return action.get();
    }
    if (transactions == null) {
      throw new IllegalStateException("Directory execution requires transactions");
    }
    return transactions.execute(
        ignored -> {
          jdbc.sql("SELECT id FROM directory_execution_lock WHERE id=1 FOR UPDATE")
              .query(Integer.class)
              .single();
          jdbc.sql("SELECT id FROM projects WHERE id=:id AND removed_at IS NULL")
              .param("id", project.id().value())
              .query(String.class)
              .optional()
              .orElseThrow(
                  () ->
                      new io.legacypilot.application.error.ResourceNotFoundException(
                          "Project", project.id().value()));
          var active =
              jdbc.sql(
                      """
          SELECT p.source FROM task_runs r JOIN tasks t ON t.id=r.task_id JOIN projects p ON p.id=t.project_id
          WHERE p.workspace_mode='DIRECT' AND r.id <> :excluded AND
            (r.status NOT IN ('SUCCEEDED','FAILED','CANCELLED') OR EXISTS
              (SELECT 1 FROM run_execution_commands c WHERE c.run_id=r.id AND c.status='RUNNING'
                AND c.lease_expires_at > CURRENT_TIMESTAMP))
          """)
                  .param("excluded", excludedRun == null ? "" : excludedRun)
                  .query(String.class)
                  .list();
          var selected = java.nio.file.Path.of(project.source().value());
          if (active.stream()
              .map(java.nio.file.Path::of)
              .anyMatch(p -> p.startsWith(selected) || selected.startsWith(p))) {
            throw new IllegalStateException("此目录或其父子目录已有未结束任务，请先结束或取消；仍可继续聊天和问答");
          }
          return action.get();
        });
  }

  @Override
  public void add(Project project) {
    try {
      jdbc.sql(
              """
              INSERT INTO projects
                (id, source, repository_path, base_revision, registered_at, workspace_mode, local_root)
              VALUES (:id, :source, :repositoryPath, :baseRevision, :registeredAt, :workspaceMode, :localRoot)
              """)
          .param("id", project.id().value())
          .param("source", project.source().value())
          .param("repositoryPath", project.repositoryPath())
          .param("baseRevision", project.baseRevision().value())
          .param("workspaceMode", project.workspaceMode().name())
          .param(
              "localRoot",
              project.direct() ? project.source().value() : null,
              java.sql.Types.VARCHAR)
          .param("registeredAt", Timestamp.from(project.registeredAt()))
          .update();
    } catch (DuplicateKeyException exception) {
      throw new IllegalStateException("Project already exists: " + project.id().value(), exception);
    }
  }

  @Override
  public Optional<Project> findById(ProjectId id) {
    return jdbc.sql(
            """
            SELECT id, source, repository_path, base_revision, registered_at, workspace_mode
            FROM projects
            WHERE id = :id AND removed_at IS NULL
            """)
        .param("id", id.value())
        .query((resultSet, rowNumber) -> mapProject(resultSet))
        .optional();
  }

  @Override
  public List<Project> findAll() {
    return jdbc.sql(
            """
            SELECT id, source, repository_path, base_revision, registered_at, workspace_mode
            FROM projects
            WHERE removed_at IS NULL
            ORDER BY registered_at DESC, id ASC
            """)
        .query((resultSet, rowNumber) -> mapProject(resultSet))
        .list();
  }

  @Override
  public void remove(ProjectId id) {
    jdbc.sql(
            "UPDATE projects SET removed_at = CURRENT_TIMESTAMP, local_root = NULL"
                + " WHERE id = :id AND removed_at IS NULL")
        .param("id", id.value())
        .update();
  }

  private static Project mapProject(java.sql.ResultSet resultSet) throws java.sql.SQLException {
    return new Project(
        new ProjectId(resultSet.getString("id")),
        new RepositoryLocation(resultSet.getString("source")),
        resultSet.getString("repository_path"),
        new GitRevision(resultSet.getString("base_revision")),
        resultSet.getTimestamp("registered_at").toInstant(),
        io.legacypilot.domain.project.WorkspaceMode.valueOf(resultSet.getString("workspace_mode")));
  }
}
