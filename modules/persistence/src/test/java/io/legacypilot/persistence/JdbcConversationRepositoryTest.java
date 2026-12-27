package io.legacypilot.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.domain.conversation.ConversationTurn.Result;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.project.GitRevision;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.project.RepositoryLocation;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.RunStatus;
import io.legacypilot.domain.run.TaskRun;
import io.legacypilot.domain.task.AcceptanceCriteria;
import io.legacypilot.domain.task.Requirement;
import io.legacypilot.domain.task.Task;
import io.legacypilot.domain.task.TaskId;
import io.legacypilot.domain.task.TaskMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class JdbcConversationRepositoryTest {

  private JdbcConversationRepository repository;

  private JdbcClient jdbc;

  private final Instant now = Instant.parse("2026-10-20T00:00:00Z");

  @BeforeEach
  void setup() {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:conversation-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = JdbcClient.create(source);
    repository =
        new JdbcConversationRepository(
            jdbc,
            new ObjectMapper(),
            new TransactionTemplate(new DataSourceTransactionManager(source)),
            Clock.fixed(now, ZoneOffset.UTC));
  }

  @Test
  void keepsLibrarySelectionDurableAndRejectsKeyReuseWithADifferentScope() {
    var conversation = repository.create(null);
    var choice = ProjectLibrary.Selection.off();
    var turn = repository.accept(conversation.id(), "AUTO", "hello", "choice", "dev", choice);
    assertEquals(choice, repository.turn(turn.id()).library());
    assertEquals(
        turn, repository.accept(conversation.id(), "AUTO", "hello", "choice", "dev", choice));
    assertThrows(
        IllegalStateException.class,
        () ->
            repository.accept(
                conversation.id(),
                "AUTO",
                "hello",
                "choice",
                "dev",
                ProjectLibrary.Selection.auto()));
    var legacy = repository.accept(conversation.id(), "AUTO", "next", "legacy-choice", "dev");
    jdbc.sql("UPDATE conversation_turns SET library_json=NULL WHERE id=:id")
        .param("id", legacy.id())
        .update();
    assertEquals(ProjectLibrary.Selection.auto(), repository.turn(legacy.id()).library());
  }

  @Test
  void ordersDurableMessagesAndRejectsStaleWorkersAndConflictingKeys() {
    var conversation = repository.create(null);
    var first = repository.accept(conversation.id(), "AUTO", "hello", "key-1", "developer");
    assertEquals(
        first, repository.accept(conversation.id(), "AUTO", "hello", "key-1", "developer"));
    assertThrows(
        IllegalStateException.class,
        () -> repository.accept(conversation.id(), "AUTO", "changed", "key-1", "developer"));
    var second = repository.accept(conversation.id(), "AUTO", "thanks", "key-2", "developer");
    assertEquals(List.of(first.id()), repository.claimable());
    assertFalse(repository.claim(second.id(), "worker"));
    assertTrue(repository.claim(first.id(), "worker"));
    assertFalse(repository.claim(first.id(), "other"));
    assertEquals("developer", repository.actor(first.id()));
    var result = new Result("CHAT", "", "hello", "greeting", List.of(), Map.of("modelCalls", "1"));
    repository.result(first.id(), "stale", result, true);
    assertEquals("PROCESSING", repository.turn(first.id()).status());
    repository.result(first.id(), "worker", result, false);
    assertEquals(result, repository.turn(first.id()).result());
    repository.result(first.id(), "worker", result, true);
    assertEquals(List.of(second.id()), repository.claimable());
    assertEquals(
        List.of(first.id()),
        repository.recent(conversation.id(), second.sequence()).stream()
            .map(item -> item.id())
            .toList());
    assertTrue(repository.claim(second.id(), "worker"));
    repository.fail(second.id(), "worker", "test failure");
    assertEquals("FAILED", repository.turn(second.id()).status());
    assertEquals(1, repository.turns(conversation.id(), first.sequence(), 10).size());
    assertEquals("hello", repository.get(conversation.id()).title());
    assertEquals(1, repository.list().size());
    assertThrows(ResourceNotFoundException.class, () -> repository.get("missing"));
    assertThrows(ResourceNotFoundException.class, () -> repository.turn("missing"));
  }

  @Test
  void bindsOnceImportsLegacyAndEnforcesExecutionSlots() {
    project("p-1");
    project("p-2");
    var conversation = repository.create(null);
    repository.bind(conversation.id(), "p-1");
    repository.require(conversation.id(), "p-1");
    repository.ensure(conversation.id(), "p-1", "ignored");
    assertThrows(
        IllegalArgumentException.class, () -> repository.require(conversation.id(), "p-2"));
    assertThrows(
        IllegalArgumentException.class, () -> repository.ensure(conversation.id(), "p-2", "wrong"));
    assertThrows(IllegalStateException.class, () -> repository.bind(conversation.id(), "p-2"));
    assertThrows(
        ResourceNotFoundException.class, () -> repository.bind(conversation.id(), "missing"));
    var tasks = new JdbcTaskRepository(jdbc);
    var runs = new JdbcTaskRunRepository(jdbc);
    var task =
        new Task(
            new TaskId("task-legacy"),
            new ProjectId("p-1"),
            conversation.id(),
            TaskMode.EXPLAIN,
            new Requirement("legacy question"),
            new AcceptanceCriteria(List.of()),
            now);
    tasks.add(task);
    assertEquals(List.of(task.id().value()), repository.unlinkedTasks());
    repository.importTask(
        task.id().value(), conversation.id(), task.mode().name(), task.requirement().text(), now);
    repository.importTask(
        task.id().value(), conversation.id(), task.mode().name(), task.requirement().text(), now);
    assertEquals(1, repository.turns(conversation.id(), 0, 10).size());
    var turn = repository.byTask(task.id().value()).orElseThrow();
    assertEquals("COMPLETED", turn.status());
    assertEquals(List.of(), repository.unlinkedTasks());
    assertTrue(repository.byTask("missing").isEmpty());
    assertEquals(
        "available", repository.withExecutionSlot(conversation.id(), null, () -> "available"));
    var run = runs.add(TaskRun.create(new RunId("run-active"), task.id(), now));
    repository.link(turn.id(), task.id().value(), run.id().value());
    assertEquals(run.id().value(), repository.turn(turn.id()).runId());
    assertThrows(
        IllegalStateException.class,
        () -> repository.withExecutionSlot(conversation.id(), null, () -> "blocked"));
    assertEquals("same-run", repository.withRunSlot(run.id().value(), () -> "same-run"));
    assertEquals("missing-run", repository.withRunSlot("missing", () -> "missing-run"));
    runs.update(run.transitionTo(RunStatus.CANCELLED, now, "cancelled"));
    assertTrue(repository.activeRun(conversation.id(), null).isEmpty());
    var projects = new JdbcProjectRepository(jdbc);
    projects.remove(new ProjectId("p-1"));
    assertEquals(0, repository.list().size());
  }

  @Test
  void reclaimsExpiredLeasesAndSerializesConcurrentAccepts() throws Exception {
    var conversation = repository.create(null);
    var turn = repository.accept(conversation.id(), "AUTO", "recover", "key", "developer");
    repository.claim(turn.id(), "old");
    jdbc.sql(
            "UPDATE conversation_turns SET lease_expires_at=TIMESTAMP '2000-01-01 00:00:00' WHERE id=:id")
        .param("id", turn.id())
        .update();
    assertEquals(List.of(turn.id()), repository.claimable());
    assertTrue(repository.claim(turn.id(), "new"));
    assertEquals(2, repository.turn(turn.id()).attempts());
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var a =
          workers.submit(
              () ->
                  repository.accept(conversation.id(), "AUTO", "concurrent", "same", "developer"));
      var b =
          workers.submit(
              () ->
                  repository.accept(conversation.id(), "AUTO", "concurrent", "same", "developer"));
      assertEquals(a.get().id(), b.get().id());
    }
    assertEquals(2, repository.turns(conversation.id(), 0, 10).size());
  }

  private void project(String id) {
    new JdbcProjectRepository(jdbc)
        .add(
            new Project(
                new ProjectId(id),
                new RepositoryLocation("/source"),
                "/source",
                new GitRevision("0123456789012345678901234567890123456789"),
                now));
  }
}
