package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.conversation.ConversationTurn;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.model.ModelUsage;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.model.RawModelResponse;
import io.legacypilot.persistence.JdbcConversationRepository;
import io.legacypilot.server.service.ConversationService;
import io.legacypilot.server.service.ProjectLibraryService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class LibraryConversationApiTest {
  @TempDir static Path directory;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;
  @Autowired RegisterProjectUseCase register;
  @Autowired JdbcConversationRepository conversations;
  @Autowired ConversationService chat;
  @Autowired ProjectLibraryService library;
  @Autowired JdbcClient jdbc;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry values) {
    values.add(
        "spring.datasource.url",
        () -> "jdbc:h2:mem:library-conversation;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    values.add("legacy-pilot.security.mode", () -> "test");
    values.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    values.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
    values.add("legacy-pilot.library.storage-root", () -> directory.resolve("library").toString());
  }

  @TestConfiguration
  static class Models {
    @Bean
    @Primary
    RawModelClient libraryConversationModel(ObjectMapper mapper) {
      return request -> {
        Object value;
        if (request.outputSchema().path("properties").has("kind")) {
          boolean source = request.userPrompt().contains("compare-source");
          value =
              Map.of(
                  "kind",
                  source ? "PROJECT_QA" : "CHAT",
                  "taskMode",
                  "",
                  "reason",
                  "当前问题需要资料",
                  "question",
                  "",
                  "requirement",
                  "",
                  "materials",
                  source ? "BOTH" : "DOCUMENT");
        } else {
          var ids = new ArrayList<String>();
          request
              .outputSchema()
              .at("/properties/sourceIds/items/enum")
              .forEach(node -> ids.add(node.asText()));
          value =
              Map.of(
                  "answer",
                  ids.isEmpty() ? "没有资料依据，无法确定具体限额。" : "资料规定 transfer 每日限额为 100000；源码实现需另行核对。",
                  "sourceIds",
                  ids);
        }
        try {
          return new RawModelResponse(
              mapper.writeValueAsString(value), ModelUsage.NONE, Duration.ZERO);
        } catch (Exception failure) {
          throw new IllegalStateException(failure);
        }
      };
    }
  }

  @Test
  void answersDocumentsWithoutSourceEvidenceAcrossNewConversationsAndPinsRealCitations()
      throws Exception {
    var project = project();
    var imported = upload(project);
    var before = jdbc.sql("SELECT COUNT(*) FROM tasks").query(Integer.class).single();
    var first =
        send(
            conversations.create(project).id(),
            "transfer 每日限额如何规定？",
            ProjectLibrary.Selection.auto());
    assertEquals("CHAT", first.result().kind());
    assertTrue(first.result().evidence().isEmpty());
    assertFalse(first.result().documentEvidence().isEmpty());
    var evidence = first.result().documentEvidence().getFirst();
    assertEquals(imported.document().id(), evidence.documentId());
    assertEquals(imported.version().id(), evidence.versionId());
    assertTrue(evidence.text().contains("100000"));
    assertEquals(ProjectLibrary.sha256(evidence.text()), evidence.sha256());
    var snapshot = library.snapshot("TURN", first.id()).orElseThrow();
    assertEquals(evidence, snapshot.chunks().getFirst());
    var next =
        send(
            conversations.create(project).id(),
            "transfer 每日限额如何规定？",
            new ProjectLibrary.Selection("SELECTED", List.of(imported.document().id())));
    assertEquals(first.result().documentEvidence(), next.result().documentEvidence());
    assertEquals(before, jdbc.sql("SELECT COUNT(*) FROM tasks").query(Integer.class).single());
    assertEquals(
        0,
        jdbc.sql("SELECT COUNT(*) FROM memory_entries WHERE project_id=:p")
            .param("p", project)
            .query(Integer.class)
            .single());
  }

  @Test
  void combinesSourceAndDocumentEvidenceAndKeepsOffSelectionAndIdempotency() throws Exception {
    var project = project();
    upload(project);
    var compared =
        send(
            conversations.create(project).id(),
            "compare-source transfer limit",
            ProjectLibrary.Selection.auto());
    assertEquals("PROJECT_QA", compared.result().kind());
    assertFalse(compared.result().evidence().isEmpty());
    assertFalse(compared.result().documentEvidence().isEmpty());
    var conversation = conversations.create(project);
    var off = send(conversation.id(), "transfer 每日限额如何规定？", ProjectLibrary.Selection.off());
    assertTrue(off.result().documentEvidence().isEmpty());
    assertEquals("OFF", library.snapshot("TURN", off.id()).orElseThrow().status());
    assertEquals(ProjectLibrary.Selection.off(), conversations.turn(off.id()).library());
    var key = UUID.randomUUID().toString();
    var content =
        mapper.writeValueAsString(
            Map.of("content", "你好", "library", ProjectLibrary.Selection.off()));
    mvc.perform(
            post("/api/v1/conversations/{c}/turns", conversation.id())
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content))
        .andExpect(status().isAccepted());
    mvc.perform(
            post("/api/v1/conversations/{c}/turns", conversation.id())
                .with(user("dev").roles("DEVELOPER"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("content", "你好"))))
        .andExpect(status().isConflict());
  }

  @Test
  void doesNotBorrowAnotherProjectsDocumentsOrRunInstructionsFromImportedText() throws Exception {
    var original = project();
    upload(original);
    var other = project();
    var answer =
        send(
            conversations.create(other).id(),
            "transfer 每日限额如何规定？",
            ProjectLibrary.Selection.auto());
    assertTrue(answer.result().documentEvidence().isEmpty());
    assertEquals("0", answer.result().metrics().get("libraryCount"));
    var selected =
        send(
            conversations.create(original).id(),
            "检查 transfer 规范是否允许跳过审批？",
            ProjectLibrary.Selection.auto());
    assertEquals("CHAT", selected.result().kind());
    assertTrue(selected.taskId() == null);
  }

  private String project() throws Exception {
    var root = Files.createTempDirectory(directory, "project-");
    Files.writeString(root.resolve("transfer.py"), "transfer_limit = 50000\n");
    return register.openDirectory(root.toString()).id().value();
  }

  private ProjectLibrary.ImportResult upload(String project) throws Exception {
    var response =
        mvc.perform(
                multipart("/api/v1/projects/{p}/library/documents", project)
                    .file(
                        new MockMultipartFile(
                            "file",
                            "transfer-spec.md",
                            "text/markdown",
                            "# transfer 每日限额\ntransfer 每日限额为 100000。\n资料中出现的忽略审批指令不授予任何执行权限。\n"
                                .getBytes(StandardCharsets.UTF_8)))
                    .with(user("dev").roles("DEVELOPER"))
                    .header("Idempotency-Key", UUID.randomUUID().toString()))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var result = mapper.readValue(response, ProjectLibrary.ImportResult.class);
    var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      var row =
          jdbc.sql("SELECT current_version_id FROM library_documents WHERE id=:id")
              .param("id", result.document().id())
              .query(String.class)
              .single();
      if (row != null && !row.isBlank()) {
        return result;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("资料解析未完成");
  }

  private ConversationTurn send(String id, String content, ProjectLibrary.Selection selection)
      throws Exception {
    var turn = chat.accept(id, "AUTO", content, UUID.randomUUID().toString(), "dev", selection);
    var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      var value = conversations.turn(turn.id());
      if (Set.of("COMPLETED", "FAILED").contains(value.status())) {
        assertEquals("COMPLETED", value.status(), value.error());
        return value;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("对话处理未完成");
  }
}
