package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.application.port.TaskRepository;
import io.legacypilot.application.port.TaskRunRepository;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.project.RepositoryLocation;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.domain.run.TaskRun;
import io.legacypilot.domain.task.AcceptanceCriteria;
import io.legacypilot.domain.task.Requirement;
import io.legacypilot.domain.task.Task;
import io.legacypilot.domain.task.TaskId;
import io.legacypilot.domain.task.TaskMode;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.observability.ReportStore;
import io.legacypilot.observability.RunReport;
import io.legacypilot.server.service.ProjectMcpReadService.VerificationView;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProjectMcpApiTest {

  @TempDir static Path directory;

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;
  @Autowired RegisterProjectUseCase register;
  @Autowired ProjectRepository projects;
  @Autowired TaskRepository tasks;
  @Autowired TaskRunRepository runs;
  @Autowired ReportStore reports;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry values) {
    values.add(
        "spring.datasource.url",
        () -> "jdbc:h2:mem:project-mcp-api;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    values.add("legacy-pilot.security.mode", () -> "test");
    values.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    values.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
    values.add("legacy-pilot.library.storage-root", () -> directory.resolve("library").toString());
  }

  @TestConfiguration
  static class Models {
    @Bean
    @Primary
    RawModelClient unusedMcpReadModel() {
      return request -> {
        throw new IllegalStateException("MCP project reads must not call a model");
      };
    }
  }

  @Test
  void exposesSanitizedProjectAndPinnedSearchEvidenceWithVerifiableHashes() throws Exception {
    var root = source();
    var original = "class Transfer {\n  int dailyLimit = 100000;\n}\n";
    Files.writeString(root.resolve("Transfer.java"), original);
    var project = register.openDirectory(root.toString());
    var info = read(base(project) + "/info");
    assertEquals(project.id().value(), info.path("projectId").asText());
    assertEquals(root.getFileName().toString(), info.path("name").asText());
    assertEquals("DIRECT", info.path("workspaceMode").asText());
    assertFalse(info.toString().contains(root.toString()));
    assertFalse(info.has("source"));
    assertFalse(info.has("repositoryPath"));
    assertEquals(3, info.path("capabilities").size());

    var result = search(project, "dailyLimit", 5);
    var match = result.path("results").get(0);
    assertFalse(result.path("truncated").asBoolean());
    assertEquals("Transfer.java", match.path("path").asText());
    assertEquals(sha256(original), match.path("contentSha256").asText());
    assertEquals(sha256(match.path("excerpt").asText()), match.path("excerptSha256").asText());
    assertEquals(1, match.path("startLine").asInt());
    assertEquals(3, match.path("endLine").asInt());
    var pinnedRevision = result.path("revision").asText();
    Files.writeString(root.resolve("Transfer.java"), original.replace("100000", "50000"));
    var pinned =
        mvc.perform(
                get(base(project) + "/source")
                    .with(user("reader").roles("AUDITOR"))
                    .param("revision", pinnedRevision)
                    .param("path", "Transfer.java")
                    .param("startLine", "2")
                    .param("endLine", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content").value("  int dailyLimit = 100000;"))
            .andExpect(jsonPath("$.contentSha256").value(sha256(original)))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertFalse(pinned.contains(root.toString()));
    assertNotEquals(pinnedRevision, read(base(project) + "/info").path("revision").asText());
    assertTrue(search(project, "dailyLimit", 5).toString().contains("50000"));
  }

  @Test
  void derivesOnlyTheRepositoryBasenameFromRemoteProjectLocations() throws Exception {
    var registered = project();
    var remote =
        new Project(
            new ProjectId("project-" + UUID.randomUUID()),
            new RepositoryLocation(
                "https://example.invalid/team/repository.git?token=private#fragment"),
            registered.repositoryPath(),
            registered.baseRevision(),
            Instant.now());
    projects.add(remote);
    var info = read(base(remote) + "/info");
    assertEquals("repository.git", info.path("name").asText());
    assertFalse(info.toString().contains("token"));
    assertFalse(info.toString().contains("fragment"));
    assertFalse(info.toString().contains("example.invalid"));
  }

  @Test
  void excludesSensitiveAndGeneratedPathsForSearchAndDirectReads() throws Exception {
    var root = source();
    Files.writeString(root.resolve("Main.java"), "class Main { int ordinary = 1; }\n");
    Files.writeString(root.resolve("credentials.json"), "privateMarker");
    Files.writeString(root.resolve(".env.txt"), "privateMarker");
    Files.writeString(root.resolve("private.key"), "privateMarker");
    Files.createDirectories(root.resolve("target"));
    Files.writeString(root.resolve("target/Generated.java"), "privateMarker");
    var project = register.openDirectory(root.toString());
    assertEquals(0, search(project, "privateMarker", 5).path("results").size());
    for (var path :
        List.of(
            "credentials.json",
            ".env.txt",
            "private.key",
            "target/Generated.java",
            "../Main.java")) {
      mvc.perform(
              get(base(project) + "/source")
                  .with(user("reader").roles("AUDITOR"))
                  .param("revision", project.baseRevision().value())
                  .param("path", path))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("SOURCE_INVALID_PATH"));
    }
  }

  @Test
  void enforcesSourceReadRolesAndHasNoExecutionOrMutationEndpoint() throws Exception {
    var project = project();
    for (var route : List.of("/info", "/source-search", "/source", "/verification")) {
      mvc.perform(get(base(project) + route)).andExpect(status().isUnauthorized());
      mvc.perform(get(base(project) + route).with(user("approver").roles("APPROVER")))
          .andExpect(status().isForbidden());
    }
    for (var role : List.of("ADMIN", "DEVELOPER", "AUDITOR")) {
      mvc.perform(get(base(project) + "/info").with(user("reader").roles(role)))
          .andExpect(status().isOk());
    }
    mvc.perform(post(base(project) + "/verification").with(user("dev").roles("DEVELOPER")))
        .andExpect(status().isMethodNotAllowed());
    assertEquals(0, tasks.findByProjectId(project.id()).size());
    mvc.perform(get("/api/v1/projects/missing/mcp/info").with(user("reader").roles("AUDITOR")))
        .andExpect(status().isNotFound());
  }

  @Test
  void rejectsInvalidQueriesRevisionsRangesAndOversizedSourceResponses() throws Exception {
    var root = source();
    Files.writeString(root.resolve("Main.java"), "class Main {}\n");
    Files.writeString(root.resolve("long.txt"), "a".repeat(16001));
    Files.write(root.resolve("binary.txt"), new byte[] {0, 1, 2});
    var project = register.openDirectory(root.toString());
    for (var query : List.of(" ", "x", "a".repeat(257), "main\nsecret")) {
      mvc.perform(
              get(base(project) + "/source-search")
                  .with(user("reader").roles("AUDITOR"))
                  .param("query", query))
          .andExpect(status().isBadRequest());
    }
    for (var limit : List.of("0", "11")) {
      mvc.perform(
              get(base(project) + "/source-search")
                  .with(user("reader").roles("AUDITOR"))
                  .param("query", "Main")
                  .param("limit", limit))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(
            get(base(project) + "/source")
                .with(user("reader").roles("AUDITOR"))
                .param("revision", "HEAD")
                .param("path", "Main.java"))
        .andExpect(status().isBadRequest());
    for (var range : List.of(new int[] {0, 1}, new int[] {2, 1}, new int[] {1, 201})) {
      mvc.perform(
              get(base(project) + "/source")
                  .with(user("reader").roles("AUDITOR"))
                  .param("revision", project.baseRevision().value())
                  .param("path", "Main.java")
                  .param("startLine", Integer.toString(range[0]))
                  .param("endLine", Integer.toString(range[1])))
          .andExpect(status().isBadRequest());
    }
    sourceRequest(project, "0".repeat(40), "Main.java", 409);
    sourceRequest(project, project.baseRevision().value(), "missing.java", 404);
    sourceRequest(project, project.baseRevision().value(), "long.txt", 413);
    sourceRequest(project, project.baseRevision().value(), "binary.txt", 422);
    var searched = search(project, "Main", 5);
    assertTrue(searched.path("truncated").asBoolean());
    assertEquals(1, searched.path("results").size());
  }

  @Test
  void reportsFileAndLineSearchBoundsEvenWhenNoMatchWasReturned() throws Exception {
    var root = source();
    for (int index = 0; index < 41; index++) {
      Files.writeString(root.resolve("File" + index + ".java"), "class Fixture {}\n");
    }
    var project = register.openDirectory(root.toString());
    var files = search(project, "absent", 10);
    assertTrue(files.path("truncated").asBoolean());
    assertEquals(0, files.path("results").size());

    var longRoot = source();
    Files.writeString(longRoot.resolve("Long.java"), "class Fixture {}\n".repeat(2001));
    var longProject = register.openDirectory(longRoot.toString());
    var lines = search(longProject, "absent", 10);
    assertTrue(lines.path("truncated").asBoolean());
    assertEquals(0, lines.path("results").size());
    var limited = search(longProject, "Fixture", 1);
    assertEquals(1, limited.path("results").size());
    assertTrue(limited.path("truncated").asBoolean());
  }

  @Test
  void readsOnlyVerificationOutcomesForRunsBelongingToTheBoundProject() throws Exception {
    var project = project();
    var other = project();
    var run = run(project);
    reports.save(
        new RunReport(
            run.id().value(),
            "SUCCEEDED",
            directory.toString(),
            1,
            0,
            BigDecimal.ZERO,
            Duration.ZERO,
            "LOW",
            List.of(directory.toString()),
            List.of(
                Map.of("name", "maven-test", "status", "PASS", "evidence", directory.toString())),
            List.of()));
    var verification = read(base(project) + "/verification?runId=" + run.id().value());
    assertEquals("SUCCEEDED", verification.path("status").asText());
    assertEquals("EXPLAIN", verification.path("taskMode").asText());
    assertEquals("maven-test", verification.path("checks").get(0).path("name").asText());
    assertEquals("PASS", verification.path("checks").get(0).path("status").asText());
    assertFalse(verification.toString().contains(directory.toString()));
    assertFalse(verification.has("trace"));
    assertFalse(verification.has("artifact"));
    assertFalse(verification.has("summary"));
    assertFalse(verification.path("checks").get(0).has("evidence"));
    mvc.perform(
            get(base(other) + "/verification")
                .with(user("reader").roles("AUDITOR"))
                .param("runId", run.id().value()))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(project) + "/verification")
                .with(user("reader").roles("AUDITOR"))
                .param("runId", run(project).id().value()))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(project) + "/verification")
                .with(user("reader").roles("AUDITOR"))
                .param("runId", "missing"))
        .andExpect(status().isNotFound());
    assertEquals(2, tasks.findByProjectId(project.id()).size());
    assertEquals(0, tasks.findByProjectId(other.id()).size());
  }

  @Test
  void verificationChecksCannotBeChangedThroughInputOrOutputCollections() {
    var originalCheck = new HashMap<>(Map.of("name", "maven-test", "status", "PASS"));
    var originalChecks = new ArrayList<Map<String, String>>();
    originalChecks.add(originalCheck);
    var view = new VerificationView("project", "run", "SUCCEEDED", "EXPLAIN", originalChecks);
    originalCheck.put("status", "FAIL");
    originalChecks.clear();
    assertEquals("PASS", view.checks().getFirst().get("status"));
    assertThrows(UnsupportedOperationException.class, () -> view.checks().clear());
    assertThrows(
        UnsupportedOperationException.class, () -> view.checks().getFirst().put("status", "FAIL"));
  }

  @Test
  void auditsAllowedAndDeniedSourceReadsWithoutRecordingSourceBodies() throws Exception {
    var root = source();
    Files.writeString(root.resolve("Main.java"), "class SensitiveBodyMarker {}\n");
    var project = register.openDirectory(root.toString());
    var logger = (Logger) LoggerFactory.getLogger("source-access-audit");
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      assertEquals(1, search(project, "Main", 5).path("results").size());
      sourceRequest(project, project.baseRevision().value(), "Main.java", 200);
      sourceRequest(project, project.baseRevision().value(), "../Main.java", 400);
      var events = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
      assertTrue(events.stream().anyMatch(event -> event.contains("outcome=ALLOWED")));
      assertEquals(1, events.stream().filter(event -> event.contains("outcome=DENIED")).count());
      assertTrue(
          events.stream().allMatch(event -> event.contains("project=" + project.id().value())));
      assertTrue(events.stream().noneMatch(event -> event.contains("SensitiveBodyMarker")));
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }

  private JsonNode read(String url) throws Exception {
    return mapper.readTree(
        mvc.perform(get(url).with(user("reader").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  private JsonNode search(Project project, String query, int limit) throws Exception {
    return mapper.readTree(
        mvc.perform(
                get(base(project) + "/source-search")
                    .with(user("reader").roles("AUDITOR"))
                    .param("query", query)
                    .param("limit", Integer.toString(limit)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString());
  }

  private void sourceRequest(Project project, String revision, String path, int expected)
      throws Exception {
    mvc.perform(
            get(base(project) + "/source")
                .with(user("reader").roles("AUDITOR"))
                .param("revision", revision)
                .param("path", path))
        .andExpect(status().is(expected));
  }

  private Project project() throws Exception {
    var root = source();
    Files.writeString(root.resolve("Main.java"), "class Main {}\n");
    return register.openDirectory(root.toString());
  }

  private static Path source() throws Exception {
    return Files.createTempDirectory(directory, "project-").toRealPath();
  }

  private TaskRun run(Project project) {
    var task =
        new Task(
            new TaskId("task-" + UUID.randomUUID()),
            project.id(),
            TaskMode.EXPLAIN,
            new Requirement("Explain source"),
            new AcceptanceCriteria(List.of()),
            Instant.now());
    tasks.add(task);
    return runs.add(
        TaskRun.create(new RunId("run-" + UUID.randomUUID()), task.id(), Instant.now()));
  }

  private static String base(Project project) {
    return "/api/v1/projects/" + project.id().value() + "/mcp";
  }

  private static String sha256(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
