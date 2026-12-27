package io.legacypilot.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Selection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

class ProjectLibraryServiceTest {

  @TempDir Path temporary;

  ProjectLibraryService library;

  JdbcClient jdbc;

  JdbcDataSource source;

  @BeforeEach
  void setup() {
    source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:library-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = JdbcClient.create(source);
    for (var project : List.of("p1", "p2")) {
      jdbc.sql(
              "INSERT INTO projects"
                  + " (id,source,repository_path,base_revision,registered_at) VALUES (:p,'source','path','abc',:now)")
          .param("p", project)
          .param("now", Timestamp.from(Instant.now()))
          .update();
    }
    library =
        new ProjectLibraryService(
            jdbc,
            new ObjectMapper().findAndRegisterModules(),
            source,
            Clock.systemUTC(),
            temporary.resolve("storage"));
  }

  @AfterEach
  void close() {
    library.stop();
  }

  ImportResult importText(String filename, String text, String key) {
    var result =
        library.upload(
            "p1",
            null,
            filename,
            text.getBytes(StandardCharsets.UTF_8),
            null,
            null,
            null,
            null,
            "developer",
            key);
    library.process("p1", result.job().id());
    return result;
  }

  ImportResult replaceText(String documentId, String text, String key) {
    var current = library.get("p1", documentId);
    return library.upload(
        "p1",
        documentId,
        current.filename(),
        text.getBytes(StandardCharsets.UTF_8),
        null,
        current.version(),
        null,
        null,
        "developer",
        key);
  }

  @Test
  void persistsWordLocationsWarningsAndExactHistoricalReferences() throws Exception {
    byte[] original;
    try (var document = new org.apache.poi.xwpf.usermodel.XWPFDocument();
        var output = new java.io.ByteArrayOutputStream()) {
      document.createParagraph().createRun().setText("转账每日限额为十万元，标记 DOCX_ACCOUNT_RULE。");
      document.write(output);
      original = output.toByteArray();
    }
    var imported =
        library.upload(
            "p1", null, "转账.docx", original, null, null, null, null, "developer", "word");
    library.process("p1", imported.job().id());
    if (!System.getProperty("os.name").startsWith("Mac")
        || !Files.isExecutable(Path.of("/usr/bin/sandbox-exec"))) {
      assertEquals("FAILED", library.job("p1", imported.job().id()).status());
      assertTrue(library.job("p1", imported.job().id()).error().contains("环境"));
      return;
    }
    assertEquals("READY", library.job("p1", imported.job().id()).status());
    var version = library.version("p1", imported.document().id(), imported.version().id());
    assertTrue(version.text().contains("# Word 段落 1"));
    assertFalse(version.warnings().isEmpty());
    var snapshot =
        library.recall(
            "p1", "TURN", "word-question", "DOCX_ACCOUNT_RULE 转账限额", Selection.auto(), 2000);
    assertEquals("Word 段落 1", snapshot.chunks().getFirst().section());
    assertTrue(library.context(snapshot).contains("extracted text only"));
    var doc = library.get("p1", imported.document().id());
    library.update("p1", doc.id(), "新版名称", null, null, doc.version(), "developer", "rename-word");
    var newer =
        library.recall("p1", "TURN", "renamed-word", "DOCX_ACCOUNT_RULE", Selection.auto(), 2000);
    assertEquals("新版名称", newer.chunks().getFirst().title());
    assertEquals("转账.docx", snapshot.chunks().getFirst().title());
    library.stop();
    library =
        new ProjectLibraryService(
            jdbc,
            new ObjectMapper().findAndRegisterModules(),
            source,
            Clock.systemUTC(),
            temporary.resolve("storage"));
    assertEquals(version.warnings(), library.version("p1", doc.id(), version.id()).warnings());
    assertEquals(snapshot, library.snapshot("TURN", "word-question").orElseThrow());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        original, library.original("p1", doc.id(), version.id()));
  }

  @Test
  void publishesHistoricalContentAgainWithoutChangingEarlierSnapshots() {
    var contentA = "# 转账规范\n普通用户每日转账限额为十万元。";
    var contentB = "# 转账规范\n普通用户每日转账限额为二十万元。";
    var first = importText("规范.md", contentA, "first-a");
    var documentId = first.document().id();
    var selection = new Selection("SELECTED", List.of(documentId));
    var firstSnapshot = library.recall("p1", "TURN", "first-a-evidence", "转账限额", selection, 2000);

    var second = replaceText(documentId, contentB, "second-b");
    library.process("p1", second.job().id());
    assertEquals(second.version().id(), library.get("p1", documentId).currentVersionId());
    var secondSnapshot = library.recall("p1", "TURN", "second-b-evidence", "转账限额", selection, 2000);

    var third = replaceText(documentId, contentA, "third-a");
    assertEquals(3, third.version().number());
    assertNotEquals(first.version().id(), third.version().id());
    assertEquals(first.version().originalSha256(), third.version().originalSha256());
    library.process("p1", third.job().id());
    assertEquals(third.version().id(), library.get("p1", documentId).currentVersionId());
    assertEquals(3, library.versions("p1", documentId).size());
    var currentSnapshot = library.recall("p1", "TURN", "third-a-evidence", "转账限额", selection, 2000);
    assertEquals(third.version().id(), currentSnapshot.chunks().getFirst().versionId());
    assertTrue(library.context(currentSnapshot).contains("十万元"));
    assertFalse(library.context(currentSnapshot).contains("二十万元"));

    assertEquals(firstSnapshot, library.snapshot("TURN", "first-a-evidence").orElseThrow());
    assertEquals(secondSnapshot, library.snapshot("TURN", "second-b-evidence").orElseThrow());
    assertEquals(first.version().id(), firstSnapshot.chunks().getFirst().versionId());
    assertEquals(second.version().id(), secondSnapshot.chunks().getFirst().versionId());
    assertTrue(library.context(secondSnapshot).contains("二十万元"));

    var duplicate = replaceText(documentId, contentA, "duplicate-latest-a");
    assertEquals(third.version().id(), duplicate.version().id());
    assertEquals(third.job().id(), duplicate.job().id());
    assertEquals(3, library.versions("p1", documentId).size());
  }

  @Test
  void queuedEarlierContentCannotOverrideLaterHistoricalContentUpload() {
    var contentA = "# 转账规范\n转账限额为十万元。";
    var first = importText("规范.md", contentA, "initial-a");
    var documentId = first.document().id();
    var queuedB = replaceText(documentId, "# 转账规范\n转账限额为二十万元。", "queued-b");
    assertEquals("QUEUED", queuedB.job().status());
    assertEquals(first.version().id(), library.get("p1", documentId).currentVersionId());

    var queuedA = replaceText(documentId, contentA, "queued-new-a");
    assertNotEquals(first.version().id(), queuedA.version().id());
    assertEquals(3, queuedA.version().number());
    var duplicate = replaceText(documentId, contentA, "duplicate-queued-a");
    assertEquals(queuedA.version().id(), duplicate.version().id());
    assertEquals(3, library.versions("p1", documentId).size());

    library.process("p1", queuedA.job().id());
    assertEquals(queuedA.version().id(), library.get("p1", documentId).currentVersionId());
    library.process("p1", queuedB.job().id());
    assertEquals("READY", library.job("p1", queuedB.job().id()).status());
    assertEquals(queuedA.version().id(), library.get("p1", documentId).currentVersionId());
    var snapshot =
        library.recall(
            "p1",
            "TURN",
            "after-out-of-order-jobs",
            "转账限额",
            new Selection("SELECTED", List.of(documentId)),
            2000);
    assertEquals(queuedA.version().id(), snapshot.chunks().getFirst().versionId());
    assertFalse(library.context(snapshot).contains("二十万元"));
  }

  @Test
  void newDocumentDoesNotDeduplicateAgainstAnotherDocumentsHistoricalContent() {
    var contentA = "# 转账规范\n转账限额为十万元。";
    var first = importText("规范.md", contentA, "old-document-a");
    var second = replaceText(first.document().id(), "# 转账规范\n转账限额为二十万元。", "old-document-b");
    library.process("p1", second.job().id());

    var newlyImported = importText("新规范.md", contentA, "new-document-a");
    assertNotEquals(first.document().id(), newlyImported.document().id());
    assertEquals(1, newlyImported.version().number());
    assertEquals(2, library.settings("p1").documentCount());
    assertEquals(
        second.version().id(), library.get("p1", first.document().id()).currentVersionId());
    assertEquals(
        newlyImported.version().id(),
        library.get("p1", newlyImported.document().id()).currentVersionId());

    var duplicate =
        library.upload(
            "p1",
            null,
            "相同内容.md",
            contentA.getBytes(StandardCharsets.UTF_8),
            null,
            null,
            null,
            null,
            "developer",
            "duplicate-new-document-a");
    assertEquals(newlyImported.document().id(), duplicate.document().id());
    assertEquals(newlyImported.version().id(), duplicate.version().id());
    assertEquals(2, library.settings("p1").documentCount());
  }

  @Test
  void pinsEvidenceAcrossReplacementDeleteBindingAndRestart() {
    var first = importText("规范.md", "# 转账规范\n普通用户转账每日限额为十万元。\n接口 /api/transfers 必须校验权限。", "first");
    var ready = library.get("p1", first.document().id());
    assertEquals("READY", ready.status());
    var snapshot = library.recall("p1", "TURN", "turn-1", "转账每日限额", Selection.auto(), 2000);
    assertFalse(snapshot.chunks().isEmpty());
    assertEquals(first.version().id(), snapshot.chunks().getFirst().versionId());
    assertTrue(library.context(snapshot).contains("十万元"));
    assertTrue(snapshot.tokens() <= 2000);
    assertTrue(library.context(snapshot).length() <= 8000);
    ProjectLibrary.validateSnapshot(snapshot);
    var updated =
        library.upload(
            "p1",
            ready.id(),
            "规范.md",
            "# 转账规范\n普通用户转账每日限额为二十万元。".getBytes(StandardCharsets.UTF_8),
            null,
            ready.version(),
            null,
            null,
            "developer",
            "replace");
    library.process("p1", updated.job().id());
    var current = library.get("p1", ready.id());
    assertEquals(updated.version().id(), current.currentVersionId());
    assertEquals(
        snapshot, library.recall("p1", "TURN", "turn-1", "ignored new query", Selection.off(), 0));
    var newer = library.recall("p1", "TURN", "turn-2", "每日限额", Selection.auto(), 2000);
    assertTrue(library.context(newer).contains("二十万元"));
    library.delete("p1", current.id(), current.version(), "developer", "delete");
    var afterDelete = library.recall("p1", "TURN", "turn-3", "每日限额", Selection.auto(), 2000);
    assertTrue(afterDelete.chunks().isEmpty());
    library.stop();
    library =
        new ProjectLibraryService(
            jdbc,
            new ObjectMapper().findAndRegisterModules(),
            source,
            Clock.systemUTC(),
            temporary.resolve("storage"));
    assertEquals(snapshot.digest(), library.bindRun("p1", "turn-1", "run-1").digest());
    assertTrue(library.context(library.snapshot("RUN", "run-1").orElseThrow()).contains("十万元"));
    assertEquals(2, library.versions("p1", current.id()).size());
    assertTrue(library.original("p1", current.id(), first.version().id()).length > 0);
    assertTrue(
        library.settings("p1").storedBytes() > first.version().bytes() + updated.version().bytes());
  }

  @Test
  void excludesCrossProjectEvidenceAndRecordsOffAndDisabled() {
    var imported = importText("limits.txt", "转账每日限额为十万元。", "limits");
    assertThrows(
        ResourceNotFoundException.class, () -> library.get("p2", imported.document().id()));
    assertThrows(
        IllegalStateException.class,
        () ->
            library.recall(
                "p2",
                "TURN",
                "cross-project",
                "限额",
                new Selection("SELECTED", List.of(imported.document().id())),
                2000));
    assertTrue(
        library
            .recall("p2", "TURN", "p2-question", "转账限额", Selection.auto(), 2000)
            .versions()
            .isEmpty());
    var disabled = library.settings("p1", false, 0, "developer", "disable");
    assertFalse(disabled.enabled());
    assertEquals(
        "DISABLED",
        library.recall("p1", "TURN", "disabled", "限额", Selection.auto(), 2000).status());
    assertEquals("OFF", library.recall("p1", "TURN", "off", "限额", Selection.off(), 2000).status());
    assertThrows(
        IllegalStateException.class,
        () ->
            library.recall(
                "p1",
                "TURN",
                "selected-disabled",
                "限额",
                new Selection("SELECTED", List.of(imported.document().id())),
                2000));
  }

  @Test
  void retainsReadyVersionOnInvalidUtf8UpdateAndChecksIdempotency() {
    var first = importText("rules.md", "# 权限规则\n转账必须先验证用户权限。", "first");
    var old = library.get("p1", first.document().id());
    var failed =
        library.upload(
            "p1",
            old.id(),
            "rules.md",
            new byte[] {(byte) 0xc3, 0x28},
            null,
            old.version(),
            null,
            null,
            "developer",
            "invalid");
    library.process("p1", failed.job().id());
    var current = library.get("p1", old.id());
    assertEquals("FAILED", current.status());
    assertTrue(current.error().contains("UTF-8"));
    assertEquals(first.version().id(), current.currentVersionId());
    var selected =
        library.recall(
            "p1",
            "TURN",
            "selected-old",
            "转账权限",
            new Selection("SELECTED", List.of(old.id())),
            2000);
    assertFalse(selected.chunks().isEmpty());
    assertEquals(first.version().id(), selected.chunks().getFirst().versionId());
    assertThrows(
        IllegalStateException.class,
        () ->
            library.recall(
                "p1",
                "TURN",
                "latest-failed",
                "转账权限",
                new Selection("SELECTED", List.of(old.id())),
                2000,
                true));
    assertTrue(library.snapshot("TURN", "latest-failed").isEmpty());
    assertEquals(
        first,
        library.upload(
            "p1",
            null,
            "rules.md",
            "# 权限规则\n转账必须先验证用户权限。".getBytes(StandardCharsets.UTF_8),
            null,
            null,
            null,
            null,
            "developer",
            "first"));
    assertThrows(
        IllegalStateException.class,
        () ->
            library.upload(
                "p1",
                null,
                "other.md",
                "不同内容".getBytes(StandardCharsets.UTF_8),
                null,
                null,
                null,
                null,
                "developer",
                "first"));
    assertThrows(
        IllegalStateException.class,
        () ->
            library.update(
                "p1", old.id(), "过期标题", null, null, old.version(), "developer", "stale"));
  }

  @Test
  void directoryPreviewRejectsChangedSourcesSkipsLinksAndReplaysBatch() throws Exception {
    var directory = Files.createDirectory(temporary.resolve("source")).toRealPath();
    Files.writeString(directory.resolve("guide.md"), "# 目录规范\n转账限额为十万元。", StandardCharsets.UTF_8);
    Files.writeString(directory.resolve(".env.txt"), "SECRET=not-imported");
    Files.createSymbolicLink(directory.resolve("linked.md"), directory.resolve("guide.md"));
    var preview = library.preview("p1", directory.toString());
    assertEquals(1, preview.candidates().size());
    var selected = List.of(preview.candidates().getFirst().id());
    var batch = library.importPreview("p1", preview.id(), selected, "developer", "batch");
    assertTrue(batch.getFirst().error().isBlank());
    Files.writeString(directory.resolve("guide.md"), "来源已变化");
    assertEquals(batch, library.importPreview("p1", preview.id(), selected, "developer", "batch"));
    var changed = library.importPreview("p1", preview.id(), selected, "developer", "batch-changed");
    assertTrue(changed.getFirst().error().contains("发生变化"));
    assertThrows(
        IllegalArgumentException.class,
        () -> library.preview("p1", directory.resolve("linked.md").toString()));
    var imported = batch.getFirst().result();
    library.delete(
        "p1",
        imported.document().id(),
        imported.document().version(),
        "developer",
        "delete-pending");
    library.process("p1", imported.job().id());
    assertEquals("CANCELLED", library.job("p1", imported.job().id()).status());
    assertTrue(library.get("p1", imported.document().id()).deleted());
  }

  @Test
  void rejectsUnsupportedOversizeAndEnsuresSmallBudgetDoesNotOverflow() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            library.upload(
                "p1",
                null,
                "manual.doc",
                new byte[] {1},
                null,
                null,
                null,
                null,
                "developer",
                "pdf"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            library.upload(
                "p1",
                null,
                "../manual.md",
                new byte[] {1},
                null,
                null,
                null,
                null,
                "developer",
                "escape"));
    var first = importText("规范.txt", "转账必须验证权限。", "short");
    var value = library.recall("p1", "TURN", "small-budget", "转账权限", Selection.auto(), 1);
    assertTrue(value.chunks().isEmpty());
    assertEquals(0, value.tokens());
    assertFalse(value.omissions().isEmpty());
    assertEquals(first.version().id(), value.versions().getFirst().versionId());
  }
}
