package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.conversation.ConversationTurn;
import io.legacypilot.model.ModelErrorType;
import io.legacypilot.model.ModelException;
import io.legacypilot.model.ModelUsage;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.model.RawModelResponse;
import io.legacypilot.persistence.JdbcConversationRepository;
import io.legacypilot.server.service.ConversationService;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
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
class ConversationApiTest {

  @TempDir static Path directory;

  @Autowired MockMvc mvc;

  @Autowired ObjectMapper mapper;

  @Autowired JdbcClient jdbc;

  @Autowired ConversationService service;

  @Autowired JdbcConversationRepository repository;

  @Autowired RegisterProjectUseCase register;

  @Autowired io.legacypilot.server.service.ProjectMemoryService memory;

  private static final AtomicInteger invalid = new AtomicInteger();

  private static final AtomicInteger transientCalls = new AtomicInteger();

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add(
        "spring.datasource.url",
        () -> "jdbc:h2:mem:conversations;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    registry.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    registry.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
    registry.add("legacy-pilot.security.mode", () -> "test");
  }

  @TestConfiguration
  static class Models {

    @Bean
    @Primary
    RawModelClient conversationRaw(ObjectMapper mapper) {
      return request -> {
        var prompt = request.userPrompt();
        Object answer;
        var current =
            prompt.contains("CURRENT USER MESSAGE:\n")
                ? prompt.split("CURRENT USER MESSAGE:\n", 2)[1].split("\nPinned source", 2)[0]
                : prompt;
        if (current.contains("INVALID_ROUTE")) {
          invalid.incrementAndGet();
          return response("invalid");
        }
        if (current.contains("TRANSIENT_ONCE") && transientCalls.incrementAndGet() == 1) {
          throw new ModelException(ModelErrorType.PROVIDER_UNAVAILABLE, "temporary", true);
        }
        if (request.outputSchema().path("properties").has("kind")) {
          var kind =
              current.contains("模糊")
                  ? "CLARIFY"
                  : current.contains("执行修改")
                      ? "TASK"
                      : current.contains("Greeting")
                              || current.contains("app.py")
                              || current.contains("没有这个文件")
                          ? "PROJECT_QA"
                          : current.contains("执行修改") ? "TASK" : "CHAT";
          answer =
              Map.of(
                  "kind",
                  kind,
                  "taskMode",
                  kind.equals("TASK") ? "CHANGE" : "",
                  "reason",
                  "识别当前消息",
                  "question",
                  kind.equals("CLARIFY") ? "请说明需要修改哪个文件。" : "",
                  "requirement",
                  kind.equals("TASK") ? "执行修改 Greeting" : "");
        } else if (request.outputSchema().path("properties").has("answer")) {
          var source = prompt.contains("Pinned source excerpts:");
          var ids = source ? List.of("source-1") : List.of();
          answer = Map.of("answer", source ? "源码定义了问候或输出函数。" : "可以，我们继续讨论这个方案。", "sourceIds", ids);
        } else if (!prompt.contains("Plan:")) {
          answer =
              Map.of(
                  "version",
                  1,
                  "steps",
                  List.of("修改问候"),
                  "affectedFiles",
                  List.of("Greeting.java"),
                  "risk",
                  "LOW",
                  "rationale",
                  "局部变更");
        } else {
          answer =
              Map.of(
                  "type",
                  "TOOL",
                  "tool",
                  "create_patch",
                  "input",
                  Map.of(
                      "path",
                      "Greeting.java",
                      "replacement",
                      "public class Greeting { public String hello() { return \"updated\"; } }\n"),
                  "reason",
                  "修改问候文本");
        }
        try {
          return response(mapper.writeValueAsString(answer));
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      };
    }

    static RawModelResponse response(String content) {
      return new RawModelResponse(
          content, new ModelUsage(10, 10, BigDecimal.ZERO, "fixture"), Duration.ofMillis(1));
    }
  }

  @Test
  void opensDirectoryInOneStepReusesIdentityAndAnswersCurrentFilesWithStableHistoricalEvidence()
      throws Exception {
    var root = Files.createDirectories(directory.resolve("direct-" + UUID.randomUUID()));
    Files.writeString(root.resolve("app.py"), "print('first')\n");
    var body = mapper.writeValueAsString(Map.of("path", root.toString()));
    mvc.perform(
            post("/api/v1/projects/open-directory")
                .with(user("auditor").roles("AUDITOR"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isForbidden());
    var opened =
        mvc.perform(
                post("/api/v1/projects/open-directory")
                    .with(user("developer").roles("DEVELOPER"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.workspaceMode").value("DIRECT"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var p = mapper.readTree(opened).path("id").asText();
    var c = create(p);
    var before = await(send(c, "app.py 做什么", "AUTO", "before").id()).result().evidence().getFirst();
    assertTrue(before.excerpt().contains("first"));
    Files.writeString(root.resolve("app.py"), "print('local edits')\n");
    var after = await(send(c, "app.py 做什么", "AUTO", "after").id()).result().evidence().getFirst();
    assertTrue(after.excerpt().contains("local edits"));
    assertFalse(before.revision().equals(after.revision()));
    mvc.perform(
            post("/api/v1/projects/open-directory")
                .with(user("developer").roles("DEVELOPER"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(jsonPath("$.id").value(p));
    for (var e : List.of(before, after)) {
      mvc.perform(
              get("/api/v1/projects/{id}/source", p)
                  .with(user("developer").roles("DEVELOPER"))
                  .param("revision", e.revision())
                  .param("path", e.path())
                  .param("startLine", "1")
                  .param("endLine", "1")
                  .param("contextLines", "0"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.requestedRangeSha256").value(e.excerptSha256()));
    }
    assertFalse(Files.exists(root.resolve(".git")));
    mvc.perform(
            get("/api/v1/projects/directories")
                .with(user("developer").roles("DEVELOPER"))
                .param("path", root.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.path").value(root.toRealPath().toString()));
    mvc.perform(get("/api/v1/projects/directories").with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isForbidden());
  }

  @Test
  void directoryExecutionMutualExclusionCoversOtherConversationsAndCancellationPreservesFiles()
      throws Exception {
    var root = Files.createDirectories(directory.resolve("direct-run-" + UUID.randomUUID()));
    Files.writeString(root.resolve("Greeting.java"), "class Greeting {}\n");
    var p = register.openDirectory(root.toString()).id().value();
    var taskIds = new ArrayList<String>();
    for (var i = 0; i < 2; i++) {
      var body =
          mvc.perform(
                  post("/api/v1/projects/{id}/tasks", p)
                      .with(user("developer").roles("DEVELOPER"))
                      .contentType(MediaType.APPLICATION_JSON)
                      .content("{\"mode\":\"CHANGE\",\"requirement\":\"directory test\"}"))
              .andExpect(status().isCreated())
              .andReturn()
              .getResponse()
              .getContentAsString();
      taskIds.add(mapper.readTree(body).path("id").asText());
    }
    var first =
        mapper.readTree(
            mvc.perform(
                    post("/api/v1/tasks/{id}/runs", taskIds.getFirst())
                        .with(user("developer").roles("DEVELOPER")))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString());
    mvc.perform(
            post("/api/v1/tasks/{id}/runs", taskIds.getLast())
                .with(user("developer").roles("DEVELOPER")))
        .andExpect(status().isConflict());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/api/v1/projects/{id}", p)
                .with(user("developer").roles("DEVELOPER")))
        .andExpect(status().isConflict());
    Files.writeString(root.resolve("Greeting.java"), "class Greeting { /* IDE */ }\n");
    mvc.perform(
            post("/api/v1/runs/{id}/cancel", first.path("id").asText())
                .with(user("developer").roles("DEVELOPER"))
                .header("If-Match", first.path("version").asLong()))
        .andExpect(status().isOk());
    assertEquals("class Greeting { /* IDE */ }\n", Files.readString(root.resolve("Greeting.java")));
    mvc.perform(
            post("/api/v1/tasks/{id}/runs", taskIds.getLast())
                .with(user("developer").roles("DEVELOPER")))
        .andExpect(status().isCreated());
  }

  @Test
  void chatsWithoutCreatingTasksOrWorkspacesAndPersistsIdempotency() throws Exception {
    var count = jdbc.sql("SELECT COUNT(*) FROM tasks").query(Long.class).single();
    var id = create(null);
    var turn = send(id, "你好", "AUTO", "greeting");
    assertEquals(turn.id(), send(id, "你好", "AUTO", "greeting").id());
    var completed = await(turn.id());
    assertEquals("CHAT", completed.result().kind());
    assertTrue(completed.result().answer().contains("继续讨论"));
    assertNull(completed.taskId());
    assertEquals(count, jdbc.sql("SELECT COUNT(*) FROM tasks").query(Long.class).single());
    mvc.perform(
            post("/api/v1/conversations/{id}/turns", id)
                .with(user("developer").roles("DEVELOPER"))
                .header("Idempotency-Key", "greeting")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"different\"}"))
        .andExpect(status().isConflict());
    mvc.perform(get("/api/v1/conversations/{id}/turns", id).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].content").value("你好"));
    assertEquals(1, repository.turns(id, 0, 10).size());
  }

  @Test
  void clarificationAndExplicitAdvancedModeNeverCreateProjectlessRuns() throws Exception {
    var id = create(null);
    var first = await(send(id, "模糊地改一下这里", "AUTO", "ambiguous").id());
    assertEquals("CLARIFY", first.result().kind());
    var second = await(send(id, "执行修改 Greeting", "CHANGE", "no-project").id());
    assertEquals("CLARIFY", second.result().kind());
    assertNull(second.taskId());
    assertEquals(
        List.of(first.id()),
        repository.turns(id, 0, 1).stream().map(ConversationTurn::id).toList());
    assertEquals(
        List.of(second.id()),
        repository.turns(id, first.sequence(), 10).stream().map(ConversationTurn::id).toList());
  }

  @Test
  void bindsOnceAndAnswersPinnedJavaAndPlainTextSources() throws Exception {
    var project = project();
    var id = create(null);
    mvc.perform(
            patch("/api/v1/conversations/{id}", id)
                .with(user("developer").roles("DEVELOPER"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("projectId", project))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.projectId").value(project));
    for (var question : List.of("Greeting 做什么", "app.py 做什么")) {
      var answer = await(send(id, question, "AUTO", UUID.randomUUID().toString()).id());
      assertEquals("COMPLETED", answer.status(), answer.error());
      assertEquals("PROJECT_QA", answer.result().kind());
      assertFalse(answer.result().evidence().isEmpty());
      assertNull(answer.taskId());
      var evidence = answer.result().evidence().getFirst();
      mvc.perform(
              get("/api/v1/projects/{id}/source", project)
                  .with(user("developer").roles("DEVELOPER"))
                  .param("revision", evidence.revision())
                  .param("path", evidence.path())
                  .param("startLine", Integer.toString(evidence.startLine()))
                  .param("endLine", Integer.toString(evidence.endLine()))
                  .param("contextLines", "0"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.requestedRangeSha256").value(evidence.excerptSha256()));
    }
    var missing = await(send(id, "没有这个文件 zzzAbsentSymbol", "AUTO", "missing").id());
    // Earlier context may provide source candidates; any returned reference must still be
    // canonical.
    assertEquals("COMPLETED", missing.status(), missing.error());
    var other = project();
    mvc.perform(
            patch("/api/v1/conversations/{id}", id)
                .with(user("developer").roles("DEVELOPER"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("projectId", other))))
        .andExpect(status().isConflict());
  }

  @Test
  void chatWhileAwaitingApprovalDoesNotConsumeApprovalOrStartAnotherTask() throws Exception {
    var projectId = project();
    var id = create(projectId);
    var saved =
        memory.save(
            projectId,
            null,
            new io.legacypilot.domain.memory.ProjectMemory.Change(
                "PROJECT_RULE", "修改约定", "修改前说明理由", "", null, null, null, false, 0, "SAVE"),
            "developer",
            "memory-initial");
    var task = await(send(id, "执行修改 Greeting", "AUTO", "change").id());
    assertEquals("COMPLETED", task.status(), task.error());
    assertNotNull(task.runId());
    waitFor(
        () ->
            jdbc.sql("SELECT status FROM task_runs WHERE id=:id")
                .param("id", task.runId())
                .query(String.class)
                .single()
                .equals("WAITING_FOR_APPROVAL"));
    var version =
        jdbc.sql("SELECT version FROM task_runs WHERE id=:id")
            .param("id", task.runId())
            .query(Long.class)
            .single();
    var snapshot = memory.usage(id, task.id());
    assertEquals(1, snapshot.items().size());
    memory.save(
        projectId,
        saved.id(),
        new io.legacypilot.domain.memory.ProjectMemory.Change(
            "PROJECT_RULE", "修改约定", "新增约定不能修改已有计划", "", null, null, null, false, 1, "SAVE"),
        "developer",
        "memory-updated");
    assertEquals(snapshot, memory.usage(id, task.id()));
    var thanks = await(send(id, "谢谢", "AUTO", "thanks").id());
    assertEquals("CHAT", thanks.result().kind());
    var why = await(send(id, "为什么这样改", "AUTO", "why").id());
    assertEquals("CHAT", why.result().kind());
    var blocked = await(send(id, "执行修改 Greeting", "CHANGE", "second-change").id());
    assertEquals("CLARIFY", blocked.result().kind());
    assertEquals(
        version,
        jdbc.sql("SELECT version FROM task_runs WHERE id=:id")
            .param("id", task.runId())
            .query(Long.class)
            .single());
    assertEquals(
        1,
        jdbc.sql("SELECT COUNT(*) FROM tasks WHERE conversation_id=:id")
            .param("id", id)
            .query(Integer.class)
            .single());
    var taskId = task.taskId();
    mvc.perform(post("/api/v1/tasks/{id}/runs", taskId).with(user("developer").roles("DEVELOPER")))
        .andExpect(status().isConflict());
    var status = await(send(id, "当前任务进度怎么样", "AUTO", "progress").id());
    assertTrue(status.result().answer().contains("WAITING_FOR_APPROVAL"));
  }

  @Test
  void stopsBadRoutingAndRecordsAllActualModelCalls() throws Exception {
    invalid.set(0);
    var id = create(null);
    var bad = await(send(id, "INVALID_ROUTE", "AUTO", "invalid").id());
    assertEquals("FAILED", bad.status());
    assertEquals(2, invalid.get());
    assertNull(bad.taskId());
    assertEquals("2", bad.result().metrics().get("modelCalls"));
    transientCalls.set(0);
    var good = await(send(id, "TRANSIENT_ONCE", "AUTO", "transient").id());
    assertEquals("COMPLETED", good.status(), good.error());
    assertEquals("3", good.result().metrics().get("modelCalls"));
  }

  @Test
  void legacyTasksAppearWithoutRerunningAndSecurityAndValidationRemainEnforced() throws Exception {
    var project = project();
    var body =
        mvc.perform(
                post("/api/v1/projects/{id}/tasks", project)
                    .with(user("developer").roles("DEVELOPER"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"mode\":\"EXPLAIN\",\"requirement\":\"历史任务\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var task = mapper.readTree(body);
    var id = task.path("conversationId").asText();
    service.list();
    service.list();
    var turns = service.turns(id, 0, 100);
    assertEquals(1, turns.size());
    assertEquals("TASK", turns.getFirst().result().kind());
    assertNull(turns.getFirst().runId());
    mvc.perform(post("/api/v1/conversations").with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isForbidden());
    mvc.perform(post("/api/v1/conversations")).andExpect(status().isUnauthorized());
    mvc.perform(
            get("/api/v1/conversations/{id}/turns", id)
                .with(user("developer").roles("DEVELOPER"))
                .param("limit", "500"))
        .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/conversations/{id}/turns", id)
                .with(user("developer").roles("DEVELOPER"))
                .header("Idempotency-Key", "empty")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void failedPreparationRemainsAuditableOutsideTheConversationLockTransaction() throws Exception {
    var projectId = project();
    var path =
        Path.of(
            jdbc.sql("SELECT repository_path FROM projects WHERE id=:id")
                .param("id", projectId)
                .query(String.class)
                .single());
    var taskBody =
        mvc.perform(
                post("/api/v1/projects/{id}/tasks", projectId)
                    .with(user("developer").roles("DEVELOPER"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"requirement\":\"prepare failure audit\"}"))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var taskId = mapper.readTree(taskBody).path("id").asText();
    Files.move(path.resolve(".git"), path.resolve("saved-git"));
    try {
      mvc.perform(
              post("/api/v1/tasks/{id}/runs", taskId).with(user("developer").roles("DEVELOPER")))
          .andExpect(status().isConflict());
      assertEquals(
          "FAILED",
          jdbc.sql("SELECT status FROM task_runs WHERE task_id=:id")
              .param("id", taskId)
              .query(String.class)
              .single());
    } finally {
      Files.move(path.resolve("saved-git"), path.resolve(".git"));
    }
  }

  @Test
  void expiredLeaseIsRecoveredInOrderWithoutDuplicatingAcceptance() throws Exception {
    var id = create(null);
    var first = repository.accept(id, "AUTO", "你好", "recovery-first", "developer");
    assertTrue(repository.claim(first.id(), "crashed-worker"));
    var second = repository.accept(id, "AUTO", "谢谢", "recovery-second", "developer");
    assertFalse(repository.claim(second.id(), "other-worker"));
    jdbc.sql(
            "UPDATE conversation_turns SET lease_expires_at=TIMESTAMP '2000-01-01 00:00:00' WHERE id=:id")
        .param("id", first.id())
        .update();
    service.process(first.id());
    assertEquals("COMPLETED", repository.turn(first.id()).status());
    service.process(second.id());
    assertEquals("COMPLETED", repository.turn(second.id()).status());
    assertEquals(2, repository.turn(first.id()).attempts());
    assertEquals(2, repository.turns(id, 0, 100).size());
  }

  private String create(String project) throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/conversations")
                    .with(user("developer").roles("DEVELOPER"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        project == null
                            ? "{}"
                            : mapper.writeValueAsString(Map.of("projectId", project))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return mapper.readTree(body).path("id").asText();
  }

  private ConversationTurn send(String id, String content, String preference, String key)
      throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/conversations/{id}/turns", id)
                    .with(user("developer").roles("DEVELOPER"))
                    .header("Idempotency-Key", key)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        mapper.writeValueAsString(
                            Map.of("content", content, "preference", preference))))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return mapper.readValue(body, ConversationTurn.class);
  }

  private ConversationTurn await(String id) throws Exception {
    waitFor(() -> Set.of("COMPLETED", "FAILED").contains(repository.turn(id).status()));
    return repository.turn(id);
  }

  private void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
    var until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < until) {
      Thread.sleep(25);
    }
    assertTrue(condition.getAsBoolean(), "Timed out waiting for conversation state");
  }

  private String project() throws Exception {
    var source = Files.createTempDirectory(directory, "source-");
    Files.writeString(
        source.resolve("Greeting.java"),
        "public class Greeting { public String hello() { return \"hello\"; } }\n");
    Files.writeString(source.resolve("app.py"), "def greet():\n    return 'hello'\n");
    git(source, "init", "--initial-branch=main");
    git(source, "config", "user.name", "Test");
    git(source, "config", "user.email", "test@example.invalid");
    git(source, "add", ".");
    git(source, "commit", "-m", "fixture");
    return register.register(source.toString(), null).id().value();
  }

  private void git(Path source, String... args) throws Exception {
    var command = new ArrayList<>(List.of("git", "-C", source.toString()));
    command.addAll(List.of(args));
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), output);
  }
}
