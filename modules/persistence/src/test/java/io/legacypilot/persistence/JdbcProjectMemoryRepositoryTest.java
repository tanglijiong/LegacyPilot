package io.legacypilot.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.domain.memory.ProjectMemory.Change;
import io.legacypilot.domain.memory.ProjectMemory.Item;
import io.legacypilot.domain.memory.ProjectMemory.Settings;
import io.legacypilot.domain.memory.ProjectMemory.Snapshot;
import io.legacypilot.domain.memory.ProjectMemory.Source;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class JdbcProjectMemoryRepositoryTest {

  JdbcProjectMemoryRepository memory;

  JdbcConversationRepository conversations;

  JdbcClient jdbc;

  Instant now = Instant.parse("2026-10-22T00:00:00Z");

  @BeforeEach
  void setup() {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:memory-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = JdbcClient.create(source);
    var mapper = new ObjectMapper().findAndRegisterModules();
    var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    var clock = Clock.fixed(now, ZoneOffset.UTC);
    memory = new JdbcProjectMemoryRepository(jdbc, mapper, tx, clock);
    conversations = new JdbcConversationRepository(jdbc, mapper, tx, clock);
    for (var p : List.of("p1", "p2")) {
      jdbc.sql(
              """
              INSERT INTO projects (id,source,repository_path,base_revision,registered_at)
              VALUES (:p,'source','path','abc',:now)
              """)
          .param("p", p)
          .param("now", java.sql.Timestamp.from(now))
          .update();
    }
  }

  Change change(String content, boolean candidate, long version, String action) {
    return new Change(
        "PROJECT_RULE", "依赖约定", content, "", null, null, null, candidate, version, action);
  }

  @Test
  void persistsVersionsReplaysWritesAndRejectsConflicts() {
    var first =
        memory.save(
            "p1",
            null,
            change("说明依赖理由", false, 0, "SAVE"),
            List.of(),
            "",
            "USER_ASSERTED",
            "dev",
            "key");
    assertEquals(
        first,
        memory.save(
            "p1",
            null,
            change("说明依赖理由", false, 0, "SAVE"),
            List.of(),
            "",
            "USER_ASSERTED",
            "dev",
            "key"));
    assertThrows(
        IllegalStateException.class,
        () ->
            memory.save(
                "p1",
                null,
                change("其他理由", false, 0, "SAVE"),
                List.of(),
                "",
                "USER_ASSERTED",
                "dev",
                "key"));
    var edited =
        memory.save(
            "p1",
            first.id(),
            change("添加理由并运行测试", false, 1, "SAVE"),
            List.of(),
            "",
            "USER_ASSERTED",
            "dev",
            "edit");
    assertEquals(2, edited.version());
    assertEquals(2, memory.versions("p1", first.id()).size());
    assertThrows(
        IllegalStateException.class,
        () ->
            memory.save(
                "p1",
                first.id(),
                change("旧版本", false, 1, "SAVE"),
                List.of(),
                "",
                "USER_ASSERTED",
                "dev",
                "stale"));
    assertThrows(
        IllegalStateException.class,
        () ->
            memory.save(
                "p1",
                null,
                change("冲突", false, 0, "SAVE"),
                List.of(),
                "",
                "USER_ASSERTED",
                "dev",
                "conflict"));
    assertThrows(ResourceNotFoundException.class, () -> memory.get("p2", first.id()));
    assertFalse(memory.events("p1", first.id()).isEmpty());
  }

  @Test
  void snapshotsStayFixedAcrossChangesAndDeletionAndRecheckSelections() {
    var conv = conversations.create("p1");
    var t = conversations.accept(conv.id(), "AUTO", "依赖", "a", "dev");
    var first =
        memory.save(
            "p1",
            null,
            change("依赖约定", false, 0, "SAVE"),
            List.of(),
            "",
            "USER_ASSERTED",
            "dev",
            "a");
    var snapshot =
        new Snapshot(
            t.id(),
            "p1",
            "AVAILABLE",
            List.of(new Item(first.id(), 1, first.kind(), first.content(), "", "", List.of())),
            "test",
            now);
    assertEquals(1, memory.snapshot(snapshot).items().size());
    memory.save(
        "p1",
        first.id(),
        change("依赖约定", false, 1, "DELETE"),
        List.of(),
        "",
        "USER_ASSERTED",
        "dev",
        "delete");
    assertEquals(1, memory.snapshot(t.id()).orElseThrow().items().size());
    var t2 = conversations.accept(conv.id(), "AUTO", "依赖", "b", "dev");
    assertTrue(
        memory
            .snapshot(new Snapshot(t2.id(), "p1", "AVAILABLE", snapshot.items(), "test", now))
            .items()
            .isEmpty());
    assertEquals("DELETED", memory.get("p1", first.id()).status());
    assertTrue(memory.active("p1").isEmpty());
  }

  @Test
  void candidateJobsAreDurableBoundedAndSuppressedAfterDeletion() {
    var settings = memory.settings("p1", new Settings(true, true, 0), "dev", "settings");
    assertEquals(1, settings.version());
    assertThrows(
        IllegalStateException.class,
        () -> memory.settings("p1", new Settings(true, false, 0), "dev", "old"));
    memory.enqueue("p1", "source");
    memory.enqueue("p1", "source");
    assertEquals(1, memory.pendingJobs().size());
    var id = memory.pendingJobs().getFirst();
    assertTrue(memory.claim(id, "worker").isPresent());
    assertTrue(memory.claim(id, "other").isEmpty());
    memory.reserveJobCall(id, "worker", 10, 1000);
    memory.jobUsage(id, "worker", 0, 12, 100);
    memory.reserveJobCall(id, "worker", 10, 1000);
    memory.reserveJobCall(id, "worker", 10, 1000);
    assertThrows(IllegalStateException.class, () -> memory.reserveJobCall(id, "worker", 10, 1000));
    memory.finishJob(id, "worker", "COMPLETED", "done");
    assertTrue(memory.pendingJobs().isEmpty());
    var c = new Change("DECISION", "方案", "使用本地数据库", "", "source", null, null, true, 0, "SAVE");
    var entry =
        memory.save(
            "p1",
            null,
            c,
            List.of(new Source("source", null, null, null, 0, 0, null, null)),
            "",
            "USER_ASSERTED",
            "worker",
            "suggest");
    assertEquals("SUGGESTED", entry.status());
    memory.save(
        "p1",
        entry.id(),
        new Change("DECISION", "方案", entry.content(), "", "source", null, null, false, 1, "REJECT"),
        entry.sources(),
        "",
        "USER_ASSERTED",
        "dev",
        "reject");
    assertThrows(
        IllegalStateException.class,
        () -> memory.save("p1", null, c, entry.sources(), "", "USER_ASSERTED", "worker", "again"));
    jdbc.sql("UPDATE projects SET removed_at=CURRENT_TIMESTAMP WHERE id='p1'").update();
    assertThrows(ResourceNotFoundException.class, () -> memory.list("p1"));
    assertThrows(ResourceNotFoundException.class, () -> memory.enqueue("p1", "more"));
  }
}
