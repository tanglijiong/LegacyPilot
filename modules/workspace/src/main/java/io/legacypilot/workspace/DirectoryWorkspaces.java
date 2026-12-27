package io.legacypilot.workspace;

import io.legacypilot.application.port.DirectorySnapshotFile;
import io.legacypilot.application.port.RepositoryInspection;
import io.legacypilot.application.port.WorkspaceDescriptor;
import io.legacypilot.domain.project.GitRevision;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.RepositoryLocation;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.WorkspaceId;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Properties;
import java.util.Set;

/** Direct workspaces keep immutable task baselines and source references outside the user tree. */
final class DirectoryWorkspaces {
  private static final Set<String> EXCLUDED =
      Set.of(
          ".git",
          ".legacy-pilot",
          "node_modules",
          "target",
          "build",
          "dist",
          "vendor",
          ".venv",
          "venv",
          "__pycache__",
          ".gradle",
          ".idea",
          ".next");
  private final GitWorkspaceService snapshots;
  private final Path state;

  DirectoryWorkspaces(GitWorkspaceService snapshots, Path state) {
    this.snapshots = snapshots;
    try {
      this.state = Files.createDirectories(state.resolve("directories")).toRealPath();
    } catch (IOException exception) {
      throw new WorkspaceException("Directory state is unavailable", exception);
    }
  }

  RepositoryInspection inspect(String value) {
    var root = root(value);
    var files = new ArrayList<DirectorySnapshotFile>();
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<Path>() {
            private long total;

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
              return !dir.equals(root)
                      && (EXCLUDED.contains(
                              java.util.Objects.requireNonNull(dir.getFileName()).toString())
                          || dir.startsWith(state.getParent()))
                  ? FileVisitResult.SKIP_SUBTREE
                  : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              var name = java.util.Objects.requireNonNull(file.getFileName()).toString();
              if (attrs.isSymbolicLink()) {
                throw new WorkspaceException("所选目录包含符号链接，请使用隔离模式或移除链接");
              }
              if (EXCLUDED.contains(name)
                  || name.equals(".env")
                  || name.startsWith(".env.")
                  || name.endsWith(".pem")
                  || name.endsWith(".key")) {
                return FileVisitResult.CONTINUE;
              }
              if (!attrs.isRegularFile()) {
                throw new WorkspaceException("Directory contains a non-regular file");
              }
              total += attrs.size();
              if (files.size() >= 20000
                  || attrs.size() > 64L * 1024 * 1024
                  || total > 256L * 1024 * 1024) {
                throw new WorkspaceException("目录有效文件超过上限（20000 个文件 / 256 MB，单文件 64 MB）");
              }
              var bytes = Files.readAllBytes(file);
              if (bytes.length != attrs.size()) {
                throw new WorkspaceException("目录正在变化，请重试");
              }
              files.add(new DirectorySnapshotFile(root.relativize(file).toString(), bytes));
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException exception) {
      throw new WorkspaceException("无法读取工作目录", exception);
    }
    var rootName = root.getFileName();
    var snapshot =
        snapshots.inspectDirectory(rootName == null ? "workspace" : rootName.toString(), files);
    return new RepositoryInspection(
        root.toString(),
        snapshot.repositoryPath(),
        snapshot.revision(),
        "LOCAL_DIRECTORY",
        true,
        snapshot.technologies(),
        snapshot.capabilities(),
        java.util.List.of());
  }

  Project snapshot(Project project) {
    var inspection = inspect(project.source().value());
    var result = view(project, inspection.repositoryPath(), inspection.revision().value());
    var properties = new Properties();
    properties.setProperty("repository", result.repositoryPath());
    save(sourceRecord(project, result.baseRevision().value()), properties);
    return result;
  }

  Project source(Project project, String revision) {
    if (project.baseRevision().value().equals(revision)) {
      return project;
    }
    var record = sourceRecord(project, revision);
    if (!Files.isRegularFile(record)) {
      throw new io.legacypilot.application.error.SourceAccessException(
          io.legacypilot.application.error.SourceAccessException.Reason.REVISION_MISMATCH,
          "此版本不属于所选目录的已记录快照");
    }
    return view(project, load(record).getProperty("repository"), revision);
  }

  synchronized WorkspaceDescriptor create(Project project, RunId runId) {
    var record = runRecord(runId);
    if (!Files.exists(record)) {
      var baseline = snapshot(project);
      var properties = new Properties();
      properties.setProperty("project", project.id().value());
      properties.setProperty("root", root(project.source().value()).toString());
      properties.setProperty("repository", baseline.repositoryPath());
      properties.setProperty("revision", baseline.baseRevision().value());
      save(record, properties);
    }
    return open(project, runId);
  }

  WorkspaceDescriptor open(Project project, RunId runId) {
    var properties = load(runRecord(runId));
    if (!project.id().value().equals(properties.getProperty("project"))
        || !root(project.source().value()).toString().equals(properties.getProperty("root"))) {
      throw new WorkspaceException("Directory workspace identity changed");
    }
    return new WorkspaceDescriptor(new WorkspaceId(runId.value()), properties.getProperty("root"));
  }

  Project baseline(Project project, RunId runId) {
    open(project, runId);
    var properties = load(runRecord(runId));
    return view(project, properties.getProperty("repository"), properties.getProperty("revision"));
  }

  synchronized void recordOutcome(Project project, RunId runId) {
    var result = snapshot(project);
    var record = runRecord(runId);
    var properties = load(record);
    properties.setProperty("result", result.repositoryPath());
    properties.setProperty("resultRevision", result.baseRevision().value());
    save(record, properties);
  }

  Project outcome(Project project, RunId runId) {
    var properties = load(runRecord(runId));
    return view(
        project,
        properties.getProperty("result", properties.getProperty("repository")),
        properties.getProperty("resultRevision", properties.getProperty("revision")));
  }

  String reviewPath(Project project, RunId runId) {
    open(project, runId);
    var properties = load(runRecord(runId));
    return properties.getProperty("result", properties.getProperty("root"));
  }

  private Path sourceRecord(Project project, String revision) {
    safe(project.id().value());
    if (revision == null || !revision.matches("[0-9a-fA-F]{40,64}")) {
      throw new WorkspaceException("Invalid directory snapshot revision");
    }
    return state.resolve("sources").resolve(project.id().value()).resolve(revision + ".properties");
  }

  private Path runRecord(RunId runId) {
    safe(runId.value());
    return state.resolve("runs").resolve(runId.value() + ".properties");
  }

  private static Project view(Project project, String repository, String revision) {
    return new Project(
        project.id(),
        new RepositoryLocation(project.source().value()),
        repository,
        new GitRevision(revision),
        project.registeredAt(),
        project.workspaceMode());
  }

  private static Path root(String value) {
    if (value == null || value.isBlank() || !Path.of(value).isAbsolute()) {
      throw new WorkspaceException("请填写后端所在机器上的目录绝对路径");
    }
    try {
      var path = Path.of(value).normalize();
      if (Files.isSymbolicLink(path)) {
        throw new WorkspaceException("工作目录不能是符号链接");
      }
      var real = path.toRealPath();
      if (!Files.isDirectory(real) || !Files.isReadable(real) || !Files.isWritable(real)) {
        throw new WorkspaceException("工作目录必须可读写");
      }
      return real;
    } catch (IOException exception) {
      throw new WorkspaceException("工作目录不存在或无法访问", exception);
    }
  }

  private static void safe(String id) {
    if (!id.matches("[A-Za-z0-9._-]+")) {
      throw new WorkspaceException("Invalid workspace identity");
    }
  }

  private static Properties load(Path record) {
    try (var stream = Files.newInputStream(record)) {
      var properties = new Properties();
      properties.load(stream);
      return properties;
    } catch (IOException exception) {
      throw new WorkspaceException("Directory baseline is unavailable", exception);
    }
  }

  private static void save(Path record, Properties properties) {
    try {
      var parent = java.util.Objects.requireNonNull(record.getParent(), "baseline parent");
      Files.createDirectories(parent);
      var temporary = Files.createTempFile(parent, ".baseline-", ".tmp");
      try {
        try (var stream = Files.newOutputStream(temporary)) {
          properties.store(stream, "LegacyPilot directory baseline");
        }
        Files.move(
            temporary, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temporary);
      }
    } catch (IOException exception) {
      throw new WorkspaceException("Unable to persist directory baseline", exception);
    }
  }
}
