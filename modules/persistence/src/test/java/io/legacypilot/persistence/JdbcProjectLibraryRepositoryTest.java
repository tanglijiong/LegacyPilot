package io.legacypilot.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.application.execution.RunExecutionCommand;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.Candidate;
import io.legacypilot.domain.library.ProjectLibrary.Chunk;
import io.legacypilot.domain.library.ProjectLibrary.Document;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Job;
import io.legacypilot.domain.library.ProjectLibrary.Preview;
import io.legacypilot.domain.library.ProjectLibrary.Selection;
import io.legacypilot.domain.library.ProjectLibrary.Snapshot;
import io.legacypilot.domain.library.ProjectLibrary.Version;
import io.legacypilot.domain.library.ProjectLibrary.VersionRef;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.TaskRun;
import io.legacypilot.domain.task.AcceptanceCriteria;
import io.legacypilot.domain.task.Requirement;
import io.legacypilot.domain.task.Task;
import io.legacypilot.domain.task.TaskId;
import io.legacypilot.domain.task.TaskMode;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class JdbcProjectLibraryRepositoryTest {

  private static final Instant NOW = Instant.parse("2026-10-22T00:00:00Z");

  @TempDir Path temporary;

  private JdbcProjectLibraryRepository library;

  private JdbcClient jdbc;

  @BeforeEach
  void setup() {
    connect("jdbc:h2:mem:library-repository-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    projects();
  }

  @Test
  void rollsBackDocumentsJobsRequestsAndAuditAsOneProjectTransaction() {
    var document = document("document", "p1", "version", true, false, 1);
    var version = version("version", "p1", document.id(), 1, "READY");
    var job = job("job", "p1", document.id(), version.id(), "QUEUED", 0, NOW);
    assertThrows(
        IllegalStateException.class,
        () ->
            library.locked(
                "p1",
                () -> {
                  library.save(document);
                  library.save(version);
                  library.save(job, null, null);
                  library.settings("p1", false, 1);
                  library.remember("p1", "request", "hash", document);
                  library.event("p1", "developer", "IMPORT", document.id(), NOW);
                  throw new IllegalStateException("abort all writes");
                }));
    assertTrue(library.documents("p1").isEmpty());
    assertTrue(library.jobs("p1", null).isEmpty());
    assertTrue(library.replay("p1", "request", "hash", Document.class).isEmpty());
    assertTrue(library.enabled("p1"));
    assertEquals(0, library.settingsVersion("p1"));
    assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM library_events").query(Integer.class).single());
    assertEquals(0, library.storedBytes("p1"));
    assertThrows(ResourceNotFoundException.class, () -> library.locked("missing", () -> true));
    assertEquals(
        document,
        library.locked(
            "p1",
            () -> {
              library.save(document);
              return library.document("p1", document.id());
            }));
  }

  @Test
  void serializesSettingsChangesWithTheProjectRowLock() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var attempted = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () ->
                  library.locked(
                      "p1",
                      () -> {
                        entered.countDown();
                        await(release);
                        library.settings("p1", false, library.settingsVersion("p1") + 1);
                        return true;
                      }));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      try {
        var second =
            executor.submit(
                () -> {
                  attempted.countDown();
                  return library.locked(
                      "p1",
                      () -> {
                        library.settings("p1", true, library.settingsVersion("p1") + 1);
                        return true;
                      });
                });
        assertTrue(attempted.await(5, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
        release.countDown();
        assertTrue(first.get(5, TimeUnit.SECONDS));
        assertTrue(second.get(5, TimeUnit.SECONDS));
      } finally {
        release.countDown();
      }
    }
    assertEquals(2, library.settingsVersion("p1"));
    assertTrue(library.enabled("p1"));
  }

  @Test
  void enforcesProjectRelationshipsAndDoesNotExposeAnotherProjectsRecords() {
    var document = document("document", "p1", "version", true, false, 1);
    library.save(document);
    library.save(version("version", "p1", document.id(), 1, "READY"));
    library.save(job("job", "p1", document.id(), "version", "QUEUED", 0, NOW), null, null);
    assertThrows(ResourceNotFoundException.class, () -> library.document("p2", document.id()));
    assertThrows(ResourceNotFoundException.class, () -> library.version("p2", "version"));
    assertThrows(ResourceNotFoundException.class, () -> library.versions("p2", document.id()));
    assertThrows(ResourceNotFoundException.class, () -> library.chunks("p2", "version"));
    assertThrows(ResourceNotFoundException.class, () -> library.job("p2", "job"));
    assertTrue(library.documents("p2").isEmpty());
    assertTrue(library.jobs("p2", document.id()).isEmpty());
    assertThrows(
        DataIntegrityViolationException.class,
        () -> library.save(document("orphan", "missing", null, true, false, 1)));
    assertThrows(
        DataIntegrityViolationException.class,
        () -> library.save(version("wrong-project", "p2", document.id(), 2, "READY")));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            library.addChunks(List.of(chunk("wrong-project", "p2", document.id(), "version", 0))));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            library.save(
                job("wrong-project", "p2", document.id(), "version", "QUEUED", 0, NOW),
                null,
                null));
    jdbc.sql("UPDATE projects SET removed_at=:now WHERE id='p1'")
        .param("now", Timestamp.from(NOW))
        .update();
    assertThrows(ResourceNotFoundException.class, () -> library.documents("p1"));
    assertThrows(ResourceNotFoundException.class, () -> library.jobs("p1", null));
    assertThrows(ResourceNotFoundException.class, () -> library.enabled("p1"));
    assertTrue(library.claimable(NOW).isEmpty());
  }

  @Test
  void updatesDocumentsAndVersionsWithoutDiscardingHistoryAndOrdersChunksByOrdinal() {
    var document = document("document", "p1", null, true, false, 1);
    library.save(document);
    var first = version("version-1", "p1", document.id(), 1, "QUEUED");
    library.save(first);
    var ready = version(first.id(), "p1", document.id(), 1, "READY");
    library.save(ready);
    var second = version("version-2", "p1", document.id(), 2, "READY");
    library.save(second);
    var current = document(document.id(), "p1", second.id(), true, false, 2);
    library.save(current);
    var early = chunk("z-early", "p1", document.id(), second.id(), 0);
    var later = chunk("a-later", "p1", document.id(), second.id(), 1);
    library.addChunks(List.of(later, early));
    library.addChunks(List.of(chunk("old", "p1", document.id(), first.id(), 0)));
    assertEquals(List.of(current), library.documents("p1"));
    assertEquals(List.of(second, ready), library.versions("p1", document.id()));
    assertEquals(List.of(early, later), library.chunks("p1", second.id()));
    assertEquals(2, library.chunkCount("p1"));
    library.save(document(document.id(), "p1", second.id(), false, false, 3));
    assertEquals(0, library.chunkCount("p1"));
    library.save(document(document.id(), "p1", second.id(), true, true, 4));
    assertEquals(0, library.chunkCount("p1"));
    assertEquals(2, library.versions("p1", document.id()).size());
    assertEquals(List.of(early, later), library.chunks("p1", second.id()));
  }

  @Test
  void claimsQueuedJobsOnceAndRecoversOnlyExpiredLeases() {
    seedLibrary();
    var queued = job("job", "p1", "document", "version", "QUEUED", 0, NOW);
    var unrelated = job("unrelated", "p1", "document", "version", "READY", 1, NOW.minusSeconds(1));
    library.save(queued, null, null);
    library.save(unrelated, null, null);
    assertEquals(1, library.queuedCount());
    assertEquals(List.of(queued), library.claimable(NOW));
    var parsing = job("job", "p1", "document", "version", "PARSING", 1, NOW);
    assertTrue(library.claim(parsing, "worker-1", NOW, NOW.plusSeconds(60)));
    assertTrue(library.owns(queued.id(), "worker-1"));
    assertFalse(library.owns(queued.id(), "worker-2"));
    assertEquals(parsing, library.job("p1", queued.id()));
    assertFalse(library.claim(parsing, "worker-2", NOW, NOW.plusSeconds(60)));
    assertTrue(library.claimable(NOW.plusSeconds(60)).isEmpty());
    assertEquals(List.of(parsing), library.claimable(NOW.plusSeconds(61)));
    var retried = job("job", "p1", "document", "version", "PARSING", 2, NOW.plusSeconds(61));
    assertTrue(library.claim(retried, "worker-2", NOW.plusSeconds(61), NOW.plusSeconds(120)));
    assertFalse(library.owns(queued.id(), "worker-1"));
    assertTrue(library.owns(queued.id(), "worker-2"));
    var completed = job("job", "p1", "document", "version", "READY", 2, NOW.plusSeconds(62));
    library.save(completed, null, null);
    assertFalse(library.owns(queued.id(), "worker-2"));
    assertEquals(0, library.queuedCount());
    assertTrue(library.claimable(NOW.plusSeconds(121)).isEmpty());
    assertEquals(List.of(completed, unrelated), library.jobs("p1", "document"));
    assertEquals(List.of(completed, unrelated), library.jobs("p1", null));
    assertTrue(library.jobs("p1", "other-document").isEmpty());
  }

  @Test
  void scopesIdempotencyKeysByProjectAndRejectsConflictingRequests() {
    seedLibrary();
    var imported =
        new ImportResult(
            library.document("p1", "document"),
            library.version("p1", "version"),
            job("job", "p1", "document", "version", "QUEUED", 0, NOW));
    assertTrue(library.replay("p1", "import", "hash", ImportResult.class).isEmpty());
    library.remember("p1", "import", "hash", imported);
    assertEquals(
        imported, library.replay("p1", "import", "hash", ImportResult.class).orElseThrow());
    assertThrows(
        IllegalStateException.class,
        () -> library.replay("p1", "import", "different", ImportResult.class));
    assertTrue(library.replay("p2", "import", "hash", ImportResult.class).isEmpty());
    library.remember("p2", "import", "other-hash", "other-result");
    assertEquals(
        "other-result", library.replay("p2", "import", "other-hash", String.class).orElseThrow());
    assertThrows(
        DataIntegrityViolationException.class,
        () -> library.remember("p1", "import", "hash", imported));
    library.event("p1", "developer", "IMPORT", "document", NOW);
    assertEquals(
        "developer",
        jdbc.sql("SELECT actor FROM library_events WHERE project_id='p1'")
            .query(String.class)
            .single());
  }

  @Test
  void preservesSnapshotEvidenceAfterCurrentDocumentsAreChangedOrDeleted() {
    seedLibrary();
    var snapshot = snapshot("TURN", "turn");
    assertTrue(library.snapshot("TURN", "turn").isEmpty());
    library.save(snapshot);
    library.save(document("document", "p1", null, false, true, 2));
    library.settings("p1", false, 1);
    assertEquals(snapshot, library.snapshot("TURN", "turn").orElseThrow());
    ProjectLibrary.validateSnapshot(library.snapshot("TURN", "turn").orElseThrow());
    assertThrows(DataIntegrityViolationException.class, () -> library.save(snapshot));
    var run = snapshot("RUN", "turn");
    library.save(run);
    assertEquals(run, library.snapshot("RUN", "turn").orElseThrow());
    assertEquals(snapshot, library.snapshot("TURN", "turn").orElseThrow());
  }

  @Test
  void countsRetainedOriginalsAndMetadataAndExpiresDirectoryPreviews() {
    seedLibrary();
    var originalsAndMetadata = library.storedBytes("p1");
    assertTrue(originalsAndMetadata > library.version("p1", "version").bytes());
    library.addChunks(List.of(chunk("chunk", "p1", "document", "version", 0)));
    var withChunk = library.storedBytes("p1");
    assertTrue(withChunk > originalsAndMetadata);
    library.save(job("job", "p1", "document", "version", "QUEUED", 0, NOW), null, null);
    library.save(snapshot("TURN", "turn"));
    library.remember("p1", "request", "hash", "保存幂等响应");
    var preview =
        new Preview(
            "preview",
            "p1",
            "/docs",
            List.of(new Candidate("candidate", "规范.md", 42, "READY", "sha")),
            NOW.plusSeconds(60));
    library.save(preview);
    assertEquals(preview, library.preview("p1", preview.id(), NOW));
    assertThrows(IllegalArgumentException.class, () -> library.preview("p2", preview.id(), NOW));
    assertThrows(
        IllegalArgumentException.class,
        () -> library.preview("p1", preview.id(), NOW.plusSeconds(60)));
    assertTrue(library.storedBytes("p1") > withChunk);
    assertEquals(0, library.storedBytes("p2"));
    library.save(document("document", "p1", "version", false, true, 2));
    assertTrue(library.storedBytes("p1") > originalsAndMetadata);
    assertEquals(0, library.chunkCount("p1"));
  }

  @Test
  void survivesFileDatabaseReconnectionWithSnapshotsRequestsJobsAndExecutionSelections() {
    var url = "jdbc:h2:file:" + temporary.resolve("library");
    connect(url);
    projects();
    seedLibrary();
    var snapshot = snapshot("TURN", "turn");
    library.save(snapshot);
    library.save(job("job", "p1", "document", "version", "QUEUED", 0, NOW), null, null);
    library.remember("p1", "request", "hash", snapshot);
    library.settings("p1", false, 3);
    var task =
        new Task(
            new TaskId("task"),
            new ProjectId("p1"),
            TaskMode.EXPLAIN,
            new Requirement("解释转账规则"),
            new AcceptanceCriteria(List.of()),
            NOW);
    new JdbcTaskRepository(jdbc).add(task);
    new JdbcTaskRunRepository(jdbc).add(TaskRun.create(new RunId("run"), task.id(), NOW));
    var commands = new JdbcRunExecutionCommandRepository(jdbc);
    var selected = new Selection("SELECTED", List.of("document"));
    var command =
        new RunExecutionCommand(
            "command",
            "run",
            RunExecutionCommand.Operation.EXECUTE,
            0,
            "execute",
            "developer",
            "correlation",
            RunExecutionCommand.Status.QUEUED,
            0,
            null,
            null,
            "",
            NOW,
            NOW,
            selected);
    commands.add(command);
    connect(url);
    assertEquals(snapshot, library.snapshot("TURN", "turn").orElseThrow());
    assertEquals(snapshot, library.replay("p1", "request", "hash", Snapshot.class).orElseThrow());
    assertEquals("version", library.document("p1", "document").currentVersionId());
    assertEquals(1, library.versions("p1", "document").size());
    assertEquals(1, library.claimable(NOW).size());
    assertFalse(library.enabled("p1"));
    assertEquals(3, library.settingsVersion("p1"));
    commands = new JdbcRunExecutionCommandRepository(jdbc);
    assertEquals(command, commands.findById(command.id()).orElseThrow());
    assertTrue(commands.claim(command.id(), "worker", NOW, NOW.plusSeconds(60)));
    assertEquals(selected, commands.findById(command.id()).orElseThrow().library());
    jdbc.sql("UPDATE run_execution_commands SET library_selection=NULL WHERE id=:id")
        .param("id", command.id())
        .update();
    assertEquals(Selection.auto(), commands.findById(command.id()).orElseThrow().library());
    jdbc.sql("UPDATE run_execution_commands SET library_selection=' ' WHERE id=:id")
        .param("id", command.id())
        .update();
    assertEquals(Selection.auto(), commands.findById(command.id()).orElseThrow().library());
    jdbc.sql("UPDATE run_execution_commands SET library_selection='broken' WHERE id=:id")
        .param("id", command.id())
        .update();
    var restoredCommands = commands;
    assertThrows(IllegalStateException.class, () -> restoredCommands.findById(command.id()));
  }

  @Test
  void reportsCorruptStoredJsonAndUnserializableValuesClearly() {
    assertThrows(IllegalStateException.class, () -> library.read("broken", Document.class));
    assertThrows(IllegalStateException.class, () -> library.json(new Object()));
  }

  private void connect(String url) {
    var source = new JdbcDataSource();
    source.setURL(url);
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = JdbcClient.create(source);
    library =
        new JdbcProjectLibraryRepository(
            jdbc,
            new ObjectMapper().findAndRegisterModules(),
            new TransactionTemplate(new DataSourceTransactionManager(source)));
  }

  private void projects() {
    for (var project : List.of("p1", "p2")) {
      jdbc.sql(
              "INSERT INTO projects (id,source,repository_path,base_revision,registered_at) "
                  + "VALUES (:p,'source','path','abc',:now)")
          .param("p", project)
          .param("now", Timestamp.from(NOW))
          .update();
    }
  }

  private void seedLibrary() {
    library.save(document("document", "p1", "version", true, false, 1));
    library.save(version("version", "p1", "document", 1, "READY"));
  }

  private static Document document(
      String id, String project, String current, boolean enabled, boolean deleted, long revision) {
    return new Document(
        id,
        project,
        "转账规范",
        "规范.md",
        List.of("业务"),
        enabled,
        deleted,
        revision,
        current,
        "/docs",
        "规范.md",
        "developer",
        NOW,
        NOW,
        "READY",
        "");
  }

  private static Version version(
      String id, String project, String document, long number, String status) {
    var text = "# 转账规范\n每日限额为十万元。";
    return new Version(
        id,
        project,
        document,
        number,
        status,
        "规范.md",
        text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
        ProjectLibrary.sha256(text),
        text,
        ProjectLibrary.sha256(text),
        "text-v1",
        "",
        NOW,
        NOW);
  }

  private static Chunk chunk(
      String id, String project, String document, String version, int ordinal) {
    var text = "每日限额为十万元。";
    return new Chunk(
        id,
        project,
        document,
        version,
        "转账规范",
        "限额",
        2,
        2,
        text,
        ProjectLibrary.sha256(text),
        ordinal);
  }

  private static Job job(
      String id,
      String project,
      String document,
      String version,
      String status,
      int attempts,
      Instant updated) {
    return new Job(id, project, document, version, status, attempts, "", NOW, updated);
  }

  private static Snapshot snapshot(String type, String id) {
    var value =
        new Snapshot(
            type,
            id,
            "p1",
            "AVAILABLE",
            new Selection("SELECTED", List.of("document")),
            "转账限额",
            List.of(
                new VersionRef(
                    "document", "version", "转账规范", ProjectLibrary.sha256("original"), "text-v1")),
            List.of(chunk("evidence", "p1", "document", "version", 0)),
            1000,
            20,
            List.of(),
            "",
            NOW,
            "");
    return new Snapshot(
        value.ownerType(),
        value.ownerId(),
        value.projectId(),
        value.status(),
        value.selection(),
        value.query(),
        value.versions(),
        value.chunks(),
        value.tokenBudget(),
        value.tokens(),
        value.omissions(),
        ProjectLibrary.snapshotDigest(value),
        value.createdAt(),
        value.reason());
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("project transaction was not released");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }
}
