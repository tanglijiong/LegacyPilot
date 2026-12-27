package io.legacypilot.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Version;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.server.service.ConversationService;
import io.legacypilot.server.service.ProjectLibraryService;
import io.legacypilot.server.service.ProjectLibraryService.SearchResult;
import io.legacypilot.server.service.ProjectLibraryService.VersionText;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class ProjectLibraryReadApiTest {

  @TempDir static Path directory;

  @Autowired MockMvc mvc;

  @Autowired ObjectMapper mapper;

  @Autowired JdbcClient jdbc;

  @Autowired RegisterProjectUseCase register;

  @Autowired ProjectLibraryService library;

  @Autowired ConversationService chat;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry values) {
    values.add(
        "spring.datasource.url",
        () -> "jdbc:h2:mem:library-read-api;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    values.add("legacy-pilot.security.mode", () -> "test");
    values.add("legacy-pilot.workspace.root", () -> directory.resolve("work").toString());
    values.add("legacy-pilot.agent.state-root", () -> directory.resolve("agent").toString());
    values.add("legacy-pilot.library.storage-root", () -> directory.resolve("library").toString());
  }

  @TestConfiguration
  static class Models {
    @Bean
    @Primary
    RawModelClient unusedReadOnlyLibraryModel() {
      return request -> {
        throw new IllegalStateException("Read-only library tools must not call a model");
      };
    }
  }

  @BeforeEach
  void useExplicitImportProcessing() {
    library.stop();
    chat.close();
  }

  @Test
  void readsAtomicEligibleCatalogWithoutHostMetadataOrStateWrites() throws Exception {
    var project = project();
    var eligible = upload(project, "eligible.md", "适用的每日限额。\n");
    var disabled = upload(project, "disabled.md", "停用的每日限额。\n");
    var deleted = upload(project, "deleted.md", "删除的每日限额。\n");
    var unready = upload(project, "unready.md", "未就绪的每日限额。\n");
    var unreadyVersion = library.version(project, unready.document().id(), unready.version().id());
    saveVersion(unreadyVersion, "PARSING", unreadyVersion.textSha256(), List.of());
    var pending =
        library.upload(
            project,
            null,
            "pending.md",
            "尚未处理。\n".getBytes(StandardCharsets.UTF_8),
            null,
            null,
            null,
            null,
            "developer",
            key());
    var current = library.get(project, disabled.document().id());
    library.update(project, current.id(), null, null, false, current.version(), "developer", key());
    current = library.get(project, deleted.document().id());
    library.delete(project, current.id(), current.version(), "developer", key());
    var before = rowCounts();
    var result =
        mvc.perform(get(base(project) + "/catalog").with(user("auditor").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.projectId").value(project))
            .andExpect(jsonPath("$.status").value("AVAILABLE"))
            .andExpect(jsonPath("$.documents.length()").value(1))
            .andExpect(jsonPath("$.documents[0].id").value(eligible.document().id()))
            .andExpect(jsonPath("$.documents[0].sourceRoot").doesNotExist())
            .andExpect(jsonPath("$.documents[0].sourcePath").doesNotExist())
            .andExpect(jsonPath("$.documents[0].createdBy").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertFalse(result.contains(pending.document().id()));
    assertEquals(8, mapper.readTree(result).path("documents").get(0).size());
    assertEquals(before, rowCounts());
    library.settings(project, false, 0, "developer", key());
    before = rowCounts();
    mvc.perform(get(base(project) + "/catalog").with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("DISABLED"))
        .andExpect(jsonPath("$.documents").isEmpty());
    assertEquals(before, rowCounts());
  }

  @Test
  void searchesPinnedCurrentChunksWithoutWritingLibraryState() throws Exception {
    var project = project();
    var imported = upload(project, "limits.md", "# 转账规范\n每日限额为十万元。\n");
    var before = rowCounts();
    var result = search(project, "每日限额", "5");
    assertEquals("AVAILABLE", result.status());
    assertEquals(project, result.projectId());
    assertEquals(1, result.hits().size());
    var hit = result.hits().getFirst();
    assertEquals(imported.version().id(), hit.chunk().versionId());
    assertEquals(imported.document().id(), hit.chunk().documentId());
    assertEquals(project, hit.chunk().projectId());
    assertEquals(ProjectLibrary.sha256(hit.chunk().text()), hit.chunk().sha256());
    assertEquals(imported.version().originalSha256(), hit.originalSha256());
    assertFalse(result.truncated());
    var text = read(project, imported, 1, 80, 16_000);
    assertEquals(hit.textSha256(), text.textSha256());
    assertEquals(ProjectLibrary.sha256(text.text()), text.snippetSha256());
    assertEquals(3, text.totalLines());
    assertEquals(3, text.endLine());
    assertTrue(text.positions().stream().anyMatch(p -> p.chunkId().equals(hit.chunk().id())));
    assertEquals(before, rowCounts());
  }

  @Test
  void requiresAuthenticationAndPreservesRolePolicyAndProjectBoundaries() throws Exception {
    var project = project();
    var other = project();
    var imported = upload(project, "limits.md", "转账限额为十万元。\n");
    mvc.perform(get(base(project) + "/search").param("query", "转账限额"))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            get(base(project) + "/search")
                .param("query", "转账限额")
                .with(user("viewer").roles("VIEWER")))
        .andExpect(status().isForbidden());
    mvc.perform(get(textUrl(project, imported))).andExpect(status().isUnauthorized());
    mvc.perform(get(textUrl(project, imported)).with(user("viewer").roles("VIEWER")))
        .andExpect(status().isForbidden());
    assertTrue(search(other, "转账限额", "5").hits().isEmpty());
    mvc.perform(get(textUrl(other, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isNotFound());
    mvc.perform(
            get(base(project) + "/documents/unknown/versions/" + imported.version().id() + "/text")
                .with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isNotFound());
    var second = upload(project, "other.md", "另一份规范。\n");
    mvc.perform(
            get(base(project)
                    + "/documents/"
                    + second.document().id()
                    + "/versions/"
                    + imported.version().id()
                    + "/text")
                .with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void readsExactHistoricalVersionAndSearchesNewCurrentVersion() throws Exception {
    var project = project();
    var imported = upload(project, "limits.md", "每日限额为十万元。\n");
    var oldText = read(project, imported, 1, 80, 16_000);
    var current = library.get(project, imported.document().id());
    var replacement =
        library.upload(
            project,
            current.id(),
            current.filename(),
            "每日限额为二十万元。\n".getBytes(StandardCharsets.UTF_8),
            null,
            current.version(),
            null,
            null,
            "developer",
            key());
    library.process(project, replacement.job().id());
    assertEquals(oldText, read(project, imported, 1, 80, 16_000));
    var hit = search(project, "每日限额", "5").hits().getFirst();
    assertEquals(replacement.version().id(), hit.chunk().versionId());
    assertTrue(hit.chunk().text().contains("二十万元"));
  }

  @Test
  void excludesDisabledDeletedAndProjectDisabledDocumentsIncludingCachedHits() throws Exception {
    var project = project();
    var imported = upload(project, "limits.md", "每日限额为十万元。\n");
    assertEquals(1, search(project, "每日限额", "5").hits().size());
    var current = library.get(project, imported.document().id());
    library.update(project, current.id(), null, null, false, current.version(), "developer", key());
    assertTrue(search(project, "每日限额", "5").hits().isEmpty());
    mvc.perform(get(textUrl(project, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isConflict());
    current = library.get(project, current.id());
    library.update(project, current.id(), null, null, true, current.version(), "developer", key());
    assertEquals(1, search(project, "每日限额", "5").hits().size());
    library.settings(project, false, 0, "developer", key());
    var disabled = search(project, "每日限额", "5");
    assertEquals("DISABLED", disabled.status());
    assertTrue(disabled.hits().isEmpty());
    mvc.perform(get(textUrl(project, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isConflict());
    library.settings(project, true, 1, "developer", key());
    current = library.get(project, current.id());
    library.delete(project, current.id(), current.version(), "developer", key());
    assertTrue(search(project, "每日限额", "5").hits().isEmpty());
    mvc.perform(get(textUrl(project, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isConflict());
  }

  @Test
  void boundsLinesCharactersPositionsAndSearchOutputWithoutBreakingUnicode() throws Exception {
    var project = project();
    var imported = upload(project, "long.md", "# " + "needle ".repeat(10_000) + "\n");
    var result = search(project, "needle", "20");
    assertTrue(result.truncated());
    assertTrue(result.hits().size() <= 20);
    assertTrue(result.hits().stream().mapToInt(h -> h.chunk().text().length()).sum() <= 16_000);
    assertTrue(result.hits().stream().allMatch(h -> h.chunk().section().length() <= 512));
    assertTrue(result.hits().stream().allMatch(ProjectLibraryService.SearchHit::sectionTruncated));
    var bounded = read(project, imported, 1, 200, 100);
    assertEquals(100, bounded.text().length());
    assertEquals(1, bounded.endLine());
    assertTrue(bounded.truncated());
    assertEquals(50, bounded.positions().size());
    assertTrue(bounded.positionsTruncated());
    assertTrue(bounded.positions().stream().allMatch(p -> p.section().length() <= 512));
    var unicode = upload(project, "unicode.md", "甲😀乙\n下一行\n");
    var shortText = read(project, unicode, 1, 2, 2);
    assertEquals("甲", shortText.text());
    assertEquals(ProjectLibrary.sha256("甲"), shortText.snippetSha256());
    var tail = read(project, unicode, 2, 80, 16_000);
    assertEquals("下一行\n", tail.text());
    assertEquals(2, tail.startLine());
    assertEquals(3, tail.endLine());
    assertFalse(tail.truncated());
  }

  @Test
  void rejectsInvalidSearchAndReadRanges() throws Exception {
    var project = project();
    var imported = upload(project, "limits.md", "每日限额为十万元。\n");
    for (var query : List.of(" ", "a".repeat(1001))) {
      mvc.perform(
              get(base(project) + "/search")
                  .param("query", query)
                  .with(user("auditor").roles("AUDITOR")))
          .andExpect(status().isBadRequest());
    }
    for (var limit : List.of("0", "21")) {
      mvc.perform(
              get(base(project) + "/search")
                  .param("query", "限额")
                  .param("limit", limit)
                  .with(user("auditor").roles("AUDITOR")))
          .andExpect(status().isBadRequest());
    }
    for (var range :
        List.of(
            new int[] {0, 1, 10},
            new int[] {2, 1, 10},
            new int[] {1, 201, 10},
            new int[] {3, 3, 10},
            new int[] {1, 1, 0},
            new int[] {1, 1, 16_001})) {
      mvc.perform(
              get(textUrl(project, imported))
                  .param("startLine", Integer.toString(range[0]))
                  .param("endLine", Integer.toString(range[1]))
                  .param("maxChars", Integer.toString(range[2]))
                  .with(user("auditor").roles("AUDITOR")))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void propagatesSavedParserWarningsAndRejectsUnreadyOrCorruptVersion() throws Exception {
    var project = project();
    var imported = upload(project, "limits.md", "每日限额为十万元。\n");
    var value = library.version(project, imported.document().id(), imported.version().id());
    var warning = "正文包含图片，需人工核对。";
    saveVersion(value, "READY", value.textSha256(), List.of(warning));
    assertEquals(List.of(warning), read(project, imported, 1, 80, 16_000).warnings());
    assertEquals(List.of(warning), search(project, "每日限额", "5").hits().getFirst().warnings());
    saveVersion(value, "PARSING", value.textSha256(), List.of());
    mvc.perform(get(textUrl(project, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isConflict());
    saveVersion(value, "READY", "0".repeat(64), List.of());
    mvc.perform(get(textUrl(project, imported)).with(user("auditor").roles("AUDITOR")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EXECUTION_CONFLICT"));
  }

  private void saveVersion(Version value, String status, String hash, List<String> warnings)
      throws Exception {
    var updated =
        new Version(
            value.id(),
            value.projectId(),
            value.documentId(),
            value.number(),
            status,
            value.filename(),
            value.bytes(),
            value.originalSha256(),
            value.text(),
            hash,
            value.parserVersion(),
            value.error(),
            value.createdAt(),
            value.updatedAt(),
            warnings);
    jdbc.sql("UPDATE library_versions SET payload=:payload WHERE id=:id")
        .param("payload", mapper.writeValueAsString(updated))
        .param("id", value.id())
        .update();
  }

  private Map<String, Long> rowCounts() {
    var result = new LinkedHashMap<String, Long>();
    for (var table :
        List.of(
            "library_documents",
            "library_versions",
            "library_chunks",
            "library_jobs",
            "library_snapshots",
            "library_previews",
            "library_settings",
            "library_requests",
            "library_events")) {
      result.put(table, jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single());
    }
    return result;
  }

  private SearchResult search(String project, String query, String limit) throws Exception {
    return mapper.readValue(
        mvc.perform(
                get(base(project) + "/search")
                    .param("query", query)
                    .param("limit", limit)
                    .with(user("auditor").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(),
        SearchResult.class);
  }

  private VersionText read(String project, ImportResult imported, int start, int end, int maxChars)
      throws Exception {
    return mapper.readValue(
        mvc.perform(
                get(textUrl(project, imported))
                    .param("startLine", Integer.toString(start))
                    .param("endLine", Integer.toString(end))
                    .param("maxChars", Integer.toString(maxChars))
                    .with(user("auditor").roles("AUDITOR")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(),
        VersionText.class);
  }

  private String project() throws Exception {
    var source = Files.createTempDirectory(directory, "project-");
    Files.writeString(source.resolve("app.py"), "print('read-only library fixture')\n");
    return register.openDirectory(source.toString()).id().value();
  }

  private ImportResult upload(String project, String filename, String text) {
    var result =
        library.upload(
            project,
            null,
            filename,
            text.getBytes(StandardCharsets.UTF_8),
            null,
            null,
            null,
            null,
            "developer",
            key());
    library.process(project, result.job().id());
    assertEquals("READY", library.job(project, result.job().id()).status());
    return result;
  }

  private static String textUrl(String project, ImportResult imported) {
    return base(project)
        + "/documents/"
        + imported.document().id()
        + "/versions/"
        + imported.version().id()
        + "/text";
  }

  private static String base(String project) {
    return "/api/v1/projects/" + project + "/library";
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }
}
