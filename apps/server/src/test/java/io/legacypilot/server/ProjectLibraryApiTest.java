package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.port.TaskRepository;
import io.legacypilot.application.port.TaskRunRepository;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.library.ProjectLibrary.Document;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Job;
import io.legacypilot.domain.library.ProjectLibrary.Preview;
import io.legacypilot.domain.library.ProjectLibrary.Selection;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.TaskRun;
import io.legacypilot.domain.task.AcceptanceCriteria;
import io.legacypilot.domain.task.Requirement;
import io.legacypilot.domain.task.Task;
import io.legacypilot.domain.task.TaskId;
import io.legacypilot.domain.task.TaskMode;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.persistence.JdbcConversationRepository;
import io.legacypilot.server.service.ConversationService;
import io.legacypilot.server.service.ProjectLibraryService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProjectLibraryApiTest {

  @TempDir static Path directory;

  @Autowired MockMvc mvc;

  @Autowired ObjectMapper mapper;

  @Autowired RegisterProjectUseCase register;

  @Autowired ProjectLibraryService library;

  @Autowired ConversationService chat;

  @Autowired JdbcConversationRepository conversations;

  @Autowired TaskRepository tasks;

  @Autowired TaskRunRepository runs;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry values) {
    values.add(
        "spring.datasource.url", () -> "jdbc:h2:mem:library-api;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    values.add("legacy-pilot.security.mode", () -> "test");
    values.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    values.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
    values.add("legacy-pilot.library.storage-root", () -> directory.resolve("library").toString());
  }

  @TestConfiguration
  static class Models {
    @Bean
    @Primary
    RawModelClient unusedLibraryManagementModel() {
      return request -> {
        throw new IllegalStateException("Library management must not call a model");
      };
    }
  }

  @BeforeEach
  void useExplicitImportProcessing() {
    library.stop();
    chat.close();
  }

  @Test
  void managesMetadataSettingsVersionsAndRetainsOriginalsAfterDeletion() throws Exception {
    var project = project();
    var original = "# 转账规范\n每日限额为十万元。\n".getBytes(StandardCharsets.UTF_8);
    var imported = upload(project, "规范.md", original);
    var ready = library.get(project, imported.document().id());
    var base = base(project) + "/documents/" + ready.id();
    mvc.perform(
            get(base(project) + "/documents")
                .with(user("reader").roles("AUDITOR"))
                .param("query", "规范")
                .param("status", "READY"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(ready.id()));
    mvc.perform(get(base).with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.currentVersionId").value(imported.version().id()));
    mvc.perform(get(base(project) + "/settings").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.documentCount").value(1))
        .andExpect(jsonPath("$.enabled").value(true));
    mvc.perform(
            patch(base(project) + "/settings")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false,\"expectedVersion\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.version").value(1));
    mvc.perform(
            patch(base(project) + "/settings")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"expectedVersion\":0}"))
        .andExpect(status().isConflict());
    mvc.perform(
            patch(base(project) + "/settings")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"expectedVersion\":1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true));
    var metadata =
        mapper.writeValueAsString(
            Map.of(
                "title", "支付规则", "tags", List.of("支付", "接口"), "expectedVersion", ready.version()));
    var edited =
        mapper.readValue(
            mvc.perform(
                    patch(base)
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(metadata))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("支付规则"))
                .andExpect(jsonPath("$.tags[1]").value("接口"))
                .andReturn()
                .getResponse()
                .getContentAsString(),
            Document.class);
    mvc.perform(
            patch(base)
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content(metadata))
        .andExpect(status().isConflict());
    mvc.perform(get(base + "/versions").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].text").value(""))
        .andExpect(jsonPath("$[0].bytes").value(original.length));
    mvc.perform(
            get(base + "/versions/" + imported.version().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.text").value(new String(original, StandardCharsets.UTF_8)));
    var download =
        mvc.perform(
                get(base + "/versions/" + imported.version().id() + "/original")
                    .with(user("reader").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse();
    assertTrue(download.getHeader("Content-Disposition").startsWith("attachment;"));
    assertArrayEquals(original, download.getContentAsByteArray());
    var replacement =
        mapper.readValue(
            mvc.perform(
                    multipart(base + "/versions")
                        .file(file("规范.md", "# 转账规范\n每日限额为二十万元。".getBytes(StandardCharsets.UTF_8)))
                        .param("expectedVersion", Long.toString(edited.version()))
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key()))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString(),
            ImportResult.class);
    library.process(project, replacement.job().id());
    ready = library.get(project, ready.id());
    assertEquals(replacement.version().id(), ready.currentVersionId());
    var disabled =
        mapper.readValue(
            mvc.perform(
                    patch(base)
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            mapper.writeValueAsString(
                                Map.of("enabled", false, "expectedVersion", ready.version()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString(),
            Document.class);
    mvc.perform(
            delete(base)
                .param("expectedVersion", Long.toString(disabled.version()))
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.deleted").value(true));
    mvc.perform(get(base(project) + "/documents").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
    mvc.perform(get(base + "/versions").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2));
    assertArrayEquals(
        original,
        mvc.perform(
                get(base + "/versions/" + imported.version().id() + "/original")
                    .with(user("reader").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsByteArray());
  }

  @Test
  void importsSelectedDirectoryFilesRefreshesSourcesAndExposesDurableJobRetries() throws Exception {
    var project = project();
    var source = Files.createTempDirectory(directory, "documents-").toRealPath();
    Files.writeString(source.resolve("directory.md"), "# 目录规范\n目录导入必须保存原件。");
    Files.writeString(source.resolve("ignored.json"), "{}");
    Files.writeString(source.resolve(".env.md"), "private");
    var preview =
        mapper.readValue(
            mvc.perform(
                    post(base(project) + "/import-previews")
                        .with(user("dev").roles("DEVELOPER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("path", source.toString()))))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(),
            Preview.class);
    assertEquals(2, preview.candidates().size());
    var candidate =
        preview.candidates().stream()
            .filter(value -> value.relativePath().equals("directory.md"))
            .findFirst()
            .orElseThrow();
    var request =
        mapper.writeValueAsString(
            Map.of("previewId", preview.id(), "candidateIds", List.of(candidate.id())));
    var batchKey = key();
    var response =
        mvc.perform(
                post(base(project) + "/imports")
                    .with(user("dev").roles("DEVELOPER"))
                    .header("Idempotency-Key", batchKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(request))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].error").value(""))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var imported =
        mapper.treeToValue(mapper.readTree(response).get(0).get("result"), ImportResult.class);
    library.process(project, imported.job().id());
    mvc.perform(
            post(base(project) + "/imports")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", batchKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(request))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].result.document.id").value(imported.document().id()));
    mvc.perform(
            get(base(project) + "/jobs")
                .param("documentId", imported.document().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].status").value("READY"));
    mvc.perform(
            get(base(project) + "/jobs/" + imported.job().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("READY"));
    mvc.perform(
            post(base(project) + "/jobs/" + imported.job().id() + "/retry")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isConflict());
    var ready = library.get(project, imported.document().id());
    Files.writeString(source.resolve("directory.md"), "# 目录规范\n目录导入必须保存原件与版本。");
    var refreshed =
        mapper.readValue(
            mvc.perform(
                    post(base(project) + "/documents/" + ready.id() + "/refresh")
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            mapper.writeValueAsString(Map.of("expectedVersion", ready.version()))))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString(),
            ImportResult.class);
    library.process(project, refreshed.job().id());
    assertEquals(refreshed.version().id(), library.get(project, ready.id()).currentVersionId());
    var invalid = upload(project, "invalid.txt", new byte[] {(byte) 0xc3, 0x28});
    assertEquals("FAILED", library.job(project, invalid.job().id()).status());
    var retried =
        mapper.readValue(
            mvc.perform(
                    post(base(project) + "/jobs/" + invalid.job().id() + "/retry")
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andReturn()
                .getResponse()
                .getContentAsString(),
            Job.class);
    library.process(project, retried.id());
    mvc.perform(
            post(base(project) + "/jobs/" + retried.id() + "/retry")
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isConflict());
  }

  @Test
  void enforcesAuthenticationWriteRolesAndUploadValidation() throws Exception {
    var project = project();
    mvc.perform(get(base(project) + "/settings")).andExpect(status().isUnauthorized());
    mvc.perform(
            multipart(base(project) + "/documents")
                .file(file("rules.md", new byte[] {1}))
                .header("Idempotency-Key", key()))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            multipart(base(project) + "/documents")
                .file(file("rules.md", new byte[] {1}))
                .with(user("reader").roles("AUDITOR"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isForbidden());
    mvc.perform(
            patch(base(project) + "/settings")
                .with(user("reader").roles("AUDITOR"))
                .header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false,\"expectedVersion\":0}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            delete(base(project) + "/documents/anything")
                .param("expectedVersion", "0")
                .with(user("reader").roles("AUDITOR"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(base(project) + "/import-previews")
                .with(user("reader").roles("AUDITOR"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("path", directory.toString()))))
        .andExpect(status().isForbidden());
    mvc.perform(get(base(project) + "/settings").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk());
    mvc.perform(
            multipart(base(project) + "/documents")
                .file(file("empty.txt", new byte[0]))
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isBadRequest());
    mvc.perform(
            multipart(base(project) + "/documents")
                .file(file("unsupported.doc", new byte[] {1}))
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key()))
        .andExpect(status().isBadRequest());
    mvc.perform(get(base(project) + "/documents/missing").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isNotFound());
  }

  @Test
  void bindsUsageToItsConversationAndTaskProjectAndKeepsProjectReadsScoped() throws Exception {
    var project = project();
    var otherProject = project();
    var imported =
        upload(project, "rules.md", "# 转账规则\n转账需要校验权限。".getBytes(StandardCharsets.UTF_8));
    var conversation = conversations.create(project);
    var otherConversation = conversations.create(otherProject);
    var turn = conversations.accept(conversation.id(), "AUTO", "转账规则是什么", key(), "dev");
    var snapshot = library.recall(project, "TURN", turn.id(), "转账规则", Selection.auto(), 2000);
    var usage =
        "/api/v1/conversations/" + conversation.id() + "/turns/" + turn.id() + "/library-usage";
    mvc.perform(get(usage).with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.digest").value(snapshot.digest()))
        .andExpect(jsonPath("$.chunks[0].versionId").value(imported.version().id()));
    mvc.perform(
            get("/api/v1/conversations/"
                    + otherConversation.id()
                    + "/turns/"
                    + turn.id()
                    + "/library-usage")
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isBadRequest());
    var run = run(project, conversation.id());
    library.bindRun(project, turn.id(), run.id().value());
    mvc.perform(
            get("/api/v1/runs/" + run.id().value() + "/library-usage")
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.digest").value(snapshot.digest()));
    var inconsistent = run(project, conversation.id());
    library.recall(otherProject, "RUN", inconsistent.id().value(), "", Selection.off(), 0);
    mvc.perform(
            get("/api/v1/runs/" + inconsistent.id().value() + "/library-usage")
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isConflict());
    var withoutSnapshot = run(project, conversation.id());
    mvc.perform(
            get("/api/v1/runs/" + withoutSnapshot.id().value() + "/library-usage")
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(otherProject) + "/documents/" + imported.document().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(otherProject)
                    + "/documents/"
                    + imported.document().id()
                    + "/versions/"
                    + imported.version().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(project) + "/documents/wrong-document/versions/" + imported.version().id())
                .with(user("reader").roles("AUDITOR")))
        .andExpect(status().isBadRequest());
  }

  private String project() throws Exception {
    var source = Files.createTempDirectory(directory, "project-");
    Files.writeString(source.resolve("app.py"), "print('library API fixture')\n");
    return register.openDirectory(source.toString()).id().value();
  }

  private ImportResult upload(String project, String filename, byte[] bytes) throws Exception {
    var result =
        mapper.readValue(
            mvc.perform(
                    multipart(base(project) + "/documents")
                        .file(file(filename, bytes))
                        .param("title", filename)
                        .with(user("dev").roles("DEVELOPER"))
                        .header("Idempotency-Key", key()))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString(),
            ImportResult.class);
    library.process(project, result.job().id());
    return result;
  }

  private TaskRun run(String project, String conversation) {
    var now = Instant.now();
    var task =
        new Task(
            new TaskId("task-" + key()),
            new ProjectId(project),
            conversation,
            TaskMode.EXPLAIN,
            new Requirement("解释转账规则"),
            new AcceptanceCriteria(List.of()),
            now);
    tasks.add(task);
    return runs.add(TaskRun.create(new RunId("run-" + key()), task.id(), now));
  }

  private static MockMultipartFile file(String filename, byte[] bytes) {
    return new MockMultipartFile("file", filename, MediaType.TEXT_PLAIN_VALUE, bytes);
  }

  private static String base(String project) {
    return "/api/v1/projects/" + project + "/library";
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }
}
