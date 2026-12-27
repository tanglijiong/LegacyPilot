package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.port.ProjectMemoryRepository;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.conversation.ConversationTurn;
import io.legacypilot.domain.memory.ProjectMemory;
import io.legacypilot.domain.memory.ProjectMemory.Change;
import io.legacypilot.domain.memory.ProjectMemory.Settings;
import io.legacypilot.model.ModelUsage;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.model.RawModelResponse;
import io.legacypilot.persistence.JdbcConversationRepository;
import io.legacypilot.server.service.ConversationService;
import io.legacypilot.server.service.MemoryExtractionWorker;
import io.legacypilot.server.service.ProjectMemoryService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProjectMemoryApiTest {

  @TempDir static Path directory;

  @Autowired MockMvc mvc;

  @Autowired ObjectMapper mapper;

  @Autowired JdbcClient jdbc;

  @Autowired ConversationService chat;

  @Autowired JdbcConversationRepository conversations;

  @Autowired ProjectMemoryService memory;

  @Autowired ProjectMemoryRepository repository;

  @Autowired MemoryExtractionWorker worker;

  @Autowired RegisterProjectUseCase register;

  static final AtomicInteger calls = new AtomicInteger();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add(
        "spring.datasource.url", () -> "jdbc:h2:mem:memory-api;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    r.add("legacy-pilot.security.mode", () -> "test");
    r.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    r.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
  }

  @TestConfiguration
  static class Models {

    @Bean
    @Primary
    RawModelClient memoryRaw(ObjectMapper mapper) {
      return request -> {
        calls.incrementAndGet();
        Object answer;
        if (request.outputSchema().path("properties").has("memories")) {
          if (request.userPrompt().contains("BROKEN_EXTRACT")) {
            return new RawModelResponse("bad", ModelUsage.NONE, Duration.ZERO);
          }
          answer =
              Map.of(
                  "memories",
                  List.of(
                      Map.of(
                          "kind",
                          "DECISION",
                          "topic",
                          "候选方案",
                          "content",
                          "使用现有数据库",
                          "conditions",
                          "",
                          "evidenceId",
                          "")));
        } else if (request.outputSchema().path("properties").has("kind")) {
          answer =
              Map.of(
                  "kind",
                  request.userPrompt().contains("inspect-code") ? "PROJECT_QA" : "CHAT",
                  "taskMode",
                  "",
                  "reason",
                  "当前请求",
                  "question",
                  "",
                  "requirement",
                  "");
        } else {
          answer =
              Map.of(
                  "answer",
                  request.userPrompt().contains("PROJECT MEMORY")
                      ? "根据项目记忆，新增依赖前需要说明理由。"
                      : "本轮没有可用的项目记忆。",
                  "sourceIds",
                  request.userPrompt().contains("Pinned source excerpts:")
                      ? List.of("source-1")
                      : List.of());
        }
        try {
          return new RawModelResponse(
              mapper.writeValueAsString(answer), ModelUsage.NONE, Duration.ZERO);
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      };
    }
  }

  @Test
  void explicitMemoryCrossesConversationsWithoutCreatingTasksAndCanBeForgotten() throws Exception {
    var p = project();
    var c = conversations.create(p);
    var before = jdbc.sql("SELECT COUNT(*) FROM tasks").query(Integer.class).single();
    var saved = send(c.id(), "记住：新增依赖前需要说明理由");
    assertTrue(saved.result().answer().contains("已保存项目记忆"));
    assertEquals("ACTIVE", repository.list(p).getFirst().status());
    assertEquals(
        "CHAT", send(conversations.create(p).id(), "我们已经验证过哪些 inspect-code 步骤？").result().kind());
    assertEquals(before, jdbc.sql("SELECT COUNT(*) FROM tasks").query(Integer.class).single());
    var next = send(conversations.create(p).id(), "新增依赖应该怎么处理？");
    assertTrue(next.result().answer().contains("根据项目记忆"));
    assertEquals("1", next.result().metrics().get("memoryCount"));
    var snapshot = memory.usage(next.conversationId(), next.id());
    assertEquals(1, snapshot.items().size());
    assertThrows(IllegalArgumentException.class, () -> memory.usage(c.id(), next.id()));
    send(c.id(), "忘记这条约定");
    assertEquals("DELETED", repository.list(p).getFirst().status());
    assertEquals(1, memory.usage(next.conversationId(), next.id()).items().size());
    var after = send(conversations.create(p).id(), "新增依赖应该怎么处理？");
    assertEquals("0", after.result().metrics().get("memoryCount"));
    var noProject = send(conversations.create(null).id(), "记住：不要新增依赖");
    assertTrue(noProject.result().answer().contains("关联项目"));
    assertEquals("CHAT", send(conversations.create(null).id(), "长期记忆怎样实现？").result().kind());
  }

  @Test
  void enforcesRolesIdempotencyOptimisticVersionsAndCandidateConfirmation() throws Exception {
    var p = project();
    mvc.perform(
            post("/api/v1/projects/{p}/memories", p)
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", "private")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"scope\":\"USER\",\"topic\":\"私人\",\"content\":\"不应保存\"}"))
        .andExpect(status().isBadRequest());
    var value = new Change("DECISION", "存储方案", "使用数据库", "", null, null, null, true, 0, "SAVE");
    var first = create(p, value, "key");
    assertEquals(first, create(p, value, "key"));
    mvc.perform(
            post("/api/v1/projects/{p}/memories", p)
                .with(user("audit").roles("AUDITOR"))
                .header("Idempotency-Key", "denied")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(value)))
        .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/projects/{p}/memories", p)).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/v1/projects/{p}/memories", p).with(user("audit").roles("AUDITOR")))
        .andExpect(status().isOk());
    mvc.perform(
            post("/api/v1/projects/{p}/memories/{id}/confirm", p, first.id())
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", "confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    mvc.perform(
            post("/api/v1/projects/{p}/memories/{id}/confirm", p, first.id())
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", "confirm")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1}"))
        .andExpect(status().isOk());
    mvc.perform(
            patch("/api/v1/projects/{p}/memories/{id}", p, first.id())
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", "stale")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"新的方案\",\"topic\":\"存储方案\",\"expectedVersion\":1}"))
        .andExpect(status().isConflict());
    mvc.perform(
            delete("/api/v1/projects/{p}/memories/{id}", p, first.id())
                .param("expectedVersion", "2")
                .header("Idempotency-Key", "delete")
                .with(user("audit").roles("AUDITOR")))
        .andExpect(status().isForbidden());
    mvc.perform(
            delete("/api/v1/projects/{p}/memories/{id}", p, first.id())
                .param("expectedVersion", "2")
                .header("Idempotency-Key", "delete")
                .with(user("dev").roles("DEVELOPER")))
        .andExpect(status().isOk());
    mvc.perform(
            get("/api/v1/projects/{p}/memories/{id}/versions", p, first.id())
                .with(user("audit").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(3));
    mvc.perform(
            get("/api/v1/projects/{p}/memories/{id}/events", p, first.id())
                .with(user("audit").roles("AUDITOR")))
        .andExpect(status().isOk());
    mvc.perform(
            get("/api/v1/projects/{p}/memories", p)
                .param("limit", "999")
                .with(user("audit").roles("AUDITOR")))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/api/v1/projects/{p}/memory-settings", p).with(user("audit").roles("AUDITOR")))
        .andExpect(status().isOk());
    mvc.perform(
            patch("/api/v1/projects/{p}/memory-settings", p)
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", "settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false,\"automaticCandidates\":false,\"version\":0}"))
        .andExpect(status().isOk());
    assertEquals(
        "DISABLED",
        memory.recall(send(conversations.create(p).id(), "聊一下").id(), p, "方案").status());
  }

  @Test
  void bindsRealSourcesRejectsForgedEvidenceSecretsAndUnverifiedRuns() throws Exception {
    var p = project();
    var other = project();
    var c = conversations.create(p);
    var t = conversations.accept(c.id(), "AUTO", "inspect-code", "source", "dev");
    conversations.claim(t.id(), "test");
    var rev =
        jdbc.sql("SELECT base_revision FROM projects WHERE id=:p")
            .param("p", p)
            .query(String.class)
            .single();
    var citation =
        new ConversationTurn.Citation(
            "source-1", "README.md", "", 1, 1, "# fixture", rev, "canonical-hash");
    conversations.result(
        t.id(),
        "test",
        new ConversationTurn.Result("PROJECT_QA", "", "文档", "source", List.of(citation), Map.of()),
        true);
    var fact =
        memory.save(
            p,
            null,
            new Change(
                "SOURCE_FACT", "文档", "项目包含说明文档", "", t.id(), "source-1", null, false, 0, "SAVE"),
            "dev",
            "fact");
    assertEquals("canonical-hash", fact.sources().getFirst().sha256());
    assertEquals("SOURCE_BOUND", fact.verification());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            memory.save(
                other,
                null,
                new Change(
                    "SOURCE_FACT", "跨项目", "不可用", "", t.id(), "source-1", null, false, 0, "SAVE"),
                "dev",
                "cross"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            memory.save(
                p,
                null,
                new Change(
                    "SOURCE_FACT", "伪造", "不可用", "", t.id(), "forged", null, false, 0, "SAVE"),
                "dev",
                "forged"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            memory.save(
                p,
                null,
                new Change(
                    "VERIFIED_PROCEDURE",
                    "经验",
                    "这样运行",
                    "Java21",
                    null,
                    null,
                    "absent",
                    false,
                    0,
                    "SAVE"),
                "dev",
                "run"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            memory.save(
                p,
                null,
                new Change(
                    "PROJECT_RULE",
                    "凭据",
                    "password: dontstorethis",
                    "",
                    null,
                    null,
                    null,
                    false,
                    0,
                    "SAVE"),
                "dev",
                "secret"));
    var s = repository.settings(p);
    repository.settings(p, new Settings(true, false, s.version()), "dev", "reset");
    jdbc.sql(
            "UPDATE projects SET base_revision='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
                + "bbbbb' WHERE id=:p")
        .param("p", p)
        .update();
    var next = conversations.accept(c.id(), "AUTO", "文档", "next", "dev");
    assertTrue(memory.recall(next.id(), p, "文档").items().isEmpty());
    assertThrows(
        IllegalStateException.class,
        () ->
            memory.save(
                p,
                fact.id(),
                new Change(null, null, null, null, null, null, null, false, 1, "CONFIRM"),
                "dev",
                "stale-source"));
  }

  @Test
  void workerProducesOnlyCandidatesAndStopsBadOutput() throws Exception {
    var p = project();
    repository.settings(p, new Settings(true, true, 0), "dev", "enabled");
    var c = conversations.create(p);
    send(c.id(), "讨论存储方案");
    worker.scan();
    var candidates = repository.list(p);
    assertEquals(1, candidates.size());
    assertEquals("SUGGESTED", candidates.getFirst().status());
    assertTrue(
        memory.recall(send(conversations.create(p).id(), "存储方案").id(), p, "方案").items().isEmpty());
    var t = send(c.id(), "BROKEN_EXTRACT");
    repository.enqueue(p, t.id());
    var jobs = repository.pendingJobs();
    for (var job : jobs) {
      worker.process(job);
    }
    assertEquals(
        "FAILED",
        jdbc.sql("SELECT state FROM memory_jobs WHERE source_id=:id")
            .param("id", t.id())
            .query(String.class)
            .single());
    assertEquals(
        2,
        jdbc.sql("SELECT calls FROM memory_jobs WHERE source_id=:id")
            .param("id", t.id())
            .query(Integer.class)
            .single());
  }

  private ProjectMemory create(String p, Change c, String key) throws Exception {
    return mapper.readValue(
        mvc.perform(
                post("/api/v1/projects/{p}/memories", p)
                    .with(user("dev").roles("DEVELOPER"))
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(c)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString(),
        ProjectMemory.class);
  }

  private ConversationTurn send(String c, String content) throws Exception {
    var t = chat.accept(c, "AUTO", content, UUID.randomUUID().toString(), "dev");
    var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!Set.of("COMPLETED", "FAILED").contains(conversations.turn(t.id()).status())
        && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    var result = conversations.turn(t.id());
    assertEquals("COMPLETED", result.status(), result.error());
    return result;
  }

  private String project() throws Exception {
    var source = Files.createTempDirectory(directory, "source-");
    Files.writeString(source.resolve("README.md"), "# fixture\n");
    for (var args :
        List.of(
            List.of("init", "--initial-branch=main"),
            List.of("config", "user.name", "Test"),
            List.of("config", "user.email", "test@example.invalid"),
            List.of("add", "."),
            List.of("commit", "-m", "fixture"))) {
      var command = new java.util.ArrayList<>(List.of("git", "-C", source.toString()));
      command.addAll(args);
      var process = new ProcessBuilder(command).redirectErrorStream(true).start();
      var output = new String(process.getInputStream().readAllBytes());
      assertEquals(0, process.waitFor(), output);
    }
    return register.register(source.toString(), null).id().value();
  }
}
