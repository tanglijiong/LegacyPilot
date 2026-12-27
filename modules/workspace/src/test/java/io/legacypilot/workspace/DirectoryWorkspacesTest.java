package io.legacypilot.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.legacypilot.application.error.SourceAccessException;
import io.legacypilot.application.port.SourceFileReader.SourceReadRequest;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.project.RepositoryLocation;
import io.legacypilot.domain.project.WorkspaceMode;
import io.legacypilot.domain.run.RunId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DirectoryWorkspacesTest {
  @TempDir Path temporary;

  private GitWorkspaceService service() {
    return new GitWorkspaceService(temporary.resolve("managed"), Duration.ofSeconds(10), 65536);
  }

  @Test
  void plainDirectoryRunsInPlaceAndPreservesFrozenBaselinesAcrossRestartAndCleanup()
      throws Exception {
    var root = Files.createDirectories(temporary.resolve("plain"));
    Files.writeString(root.resolve("app.py"), "print('before')\n");
    var service = service();
    var opened = service.openDirectory(root.toString());
    var project =
        new Project(
            new ProjectId("project-direct"),
            new RepositoryLocation(opened.source()),
            opened.repositoryPath(),
            opened.revision(),
            Instant.EPOCH,
            WorkspaceMode.DIRECT);
    Files.writeString(root.resolve("app.py"), "print('local changes')\n");
    var run = new RunId("run-direct");
    var descriptor = service.create(project, run);
    assertEquals(root.toRealPath().toString(), descriptor.path());
    assertFalse(Files.exists(root.resolve(".git")));
    assertFalse(Files.exists(root.resolve(".legacypilot-workspace")));
    var baseline = service.baseline(project, run);
    var reader = new GitSourceFileReader(1048576, Duration.ofSeconds(10)).withWorkspaces(service);
    assertEquals(
        "print('local changes')",
        reader
            .read(
                baseline,
                new SourceReadRequest(baseline.baseRevision().value(), "app.py", 1, 1, 0, false))
            .content());
    Files.writeString(root.resolve("app.py"), "print('agent changes')\n");
    service.recordOutcome(project, run);
    assertEquals(
        "print('agent changes')",
        reader
            .read(
                service.outcome(project, run),
                new SourceReadRequest(
                    service.outcome(project, run).baseRevision().value(), "app.py", 1, 1, 0, false))
            .content());
    Files.writeString(root.resolve("app.py"), "print('later editing')\n");
    var restarted = service();
    assertEquals(descriptor, restarted.create(project, run));
    assertEquals(baseline, restarted.baseline(project, run));
    assertEquals(
        "print('agent changes')\n",
        Files.readString(
            Path.of(restarted.reviewPath(project, run, descriptor)).resolve("app.py")));
    restarted.cleanup(project, run, descriptor.id());
    assertEquals("print('later editing')\n", Files.readString(root.resolve("app.py")));
    assertEquals(
        "print('local changes')",
        reader
            .read(
                project,
                new SourceReadRequest(baseline.baseRevision().value(), "app.py", 1, 1, 0, false))
            .content());
    assertThrows(
        SourceAccessException.class, () -> restarted.sourceAtRevision(project, "a".repeat(40)));
  }

  @Test
  void snapshotsPruneDependenciesAndSecretsAndRejectSymlinks() throws Exception {
    var root = Files.createDirectories(temporary.resolve("filtered"));
    Files.writeString(root.resolve("README.md"), "hello\n");
    Files.writeString(root.resolve(".env"), "secret");
    Files.writeString(
        Files.createDirectories(root.resolve("node_modules/deep")).resolve("big"), "dependency");
    var inspection = service().openDirectory(root.toString());
    var snapshot = Path.of(inspection.repositoryPath());
    assertTrue(Files.exists(snapshot.resolve("README.md")));
    assertFalse(Files.exists(snapshot.resolve("node_modules")));
    assertFalse(Files.exists(snapshot.resolve(".env")));
    Files.createSymbolicLink(root.resolve("link"), temporary);
    assertThrows(WorkspaceException.class, () -> service().openDirectory(root.toString()));
    assertThrows(WorkspaceException.class, () -> service().openDirectory("relative"));
  }
}
