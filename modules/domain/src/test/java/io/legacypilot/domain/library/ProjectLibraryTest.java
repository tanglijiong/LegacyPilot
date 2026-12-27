package io.legacypilot.domain.library;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.legacypilot.domain.conversation.ConversationTurn;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ProjectLibraryTest {

  private static final Instant NOW = Instant.parse("2026-10-22T00:00:00Z");
  private static final String TEXT = "Transfers must validate the daily limit.";
  private static final String ORIGINAL_HASH = ProjectLibrary.sha256("original document");

  @Test
  void defaultsToAutomaticSelectionAndFreezesTheSelectedDocuments() {
    assertEquals(ProjectLibrary.Selection.auto(), new ProjectLibrary.Selection(null, null));
    assertEquals("OFF", ProjectLibrary.Selection.off().mode());
    var documentIds = new ArrayList<>(List.of("doc-1", "doc-2"));
    var selection = new ProjectLibrary.Selection("SELECTED", documentIds);

    documentIds.clear();

    assertEquals(List.of("doc-1", "doc-2"), selection.documentIds());
    assertThrows(UnsupportedOperationException.class, () -> selection.documentIds().clear());
  }

  @Test
  void rejectsInvalidSelectionModesAndDocumentLists() {
    assertAll(
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("UNKNOWN", List.of())),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("SELECTED", null)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("SELECTED", List.of(" "))),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("SELECTED", Arrays.asList("doc-1", null))),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("AUTO", List.of("doc-1"))),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new ProjectLibrary.Selection("OFF", List.of("doc-1"))),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    new ProjectLibrary.Selection(
                        "SELECTED",
                        java.util.stream.IntStream.range(0, 201)
                            .mapToObj(index -> "doc-" + index)
                            .toList())));
  }

  @Test
  void hashesTheOriginalUtf8ContentWithSha256() {
    assertEquals(
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        ProjectLibrary.sha256("abc"));
    assertEquals(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        ProjectLibrary.sha256(new byte[0]));
    assertEquals(
        ProjectLibrary.sha256("资料\n第二行".getBytes(StandardCharsets.UTF_8)),
        ProjectLibrary.sha256("资料\n第二行"));
    assertNotEquals(ProjectLibrary.sha256(TEXT), ProjectLibrary.sha256(TEXT + "\n"));
  }

  @Test
  void preservesSourceLocationsAndRejectsInvalidChunkLocationsOrContent() {
    var chunk =
        chunk("chunk-1", "project-1", "doc-1", "version-1", "Limits", "Daily", 7, 8, TEXT, 0);
    assertEquals(7, chunk.startLine());
    assertEquals(8, chunk.endLine());
    assertEquals(ProjectLibrary.sha256(TEXT), chunk.sha256());
    assertAll(
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> chunk("c", "p", "d", "v", "t", "s", 0, 2, TEXT, 0)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> chunk("c", "p", "d", "v", "t", "s", 2, 1, TEXT, 0)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    new ProjectLibrary.Chunk(
                        "c", "p", "d", "v", "t", "s", 1, 1, TEXT, ORIGINAL_HASH, 0)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    new ProjectLibrary.Chunk(
                        "c", "p", "d", "v", "t", "s", 1, 1, null, ORIGINAL_HASH, 0)));
    for (int missing = 0; missing < 4; missing++) {
      var ids = new String[] {"c", "p", "d", "v"};
      ids[missing] = null;
      assertThrows(
          IllegalArgumentException.class,
          () -> chunk(ids[0], ids[1], ids[2], ids[3], "t", "s", 1, 1, TEXT, 0));
    }
  }

  @Test
  void validatesAvailableEvidenceAndKeepsTheDigestWhenBindingATurnToARun() {
    var fixture = new SnapshotFixture();
    var turnSnapshot = fixture.signed();
    assertDoesNotThrow(() -> ProjectLibrary.validateSnapshot(turnSnapshot));

    fixture.ownerType = "RUN";
    fixture.ownerId = "run-1";
    fixture.createdAt = NOW.plusSeconds(30);
    fixture.reason = "bound to execution";
    var runSnapshot = fixture.signed();

    assertEquals(turnSnapshot.digest(), runSnapshot.digest());
    assertEquals(turnSnapshot.chunks(), runSnapshot.chunks());
    assertDoesNotThrow(() -> ProjectLibrary.validateSnapshot(runSnapshot));
  }

  @Test
  void includesTheProjectSelectionQueryBudgetVersionsChunksAndOmissionsInTheDigest() {
    var original = new SnapshotFixture().signed();
    var changes =
        List.<Consumer<SnapshotFixture>>of(
            fixture -> fixture.projectId = "project-2",
            fixture -> fixture.status = "OFF",
            fixture ->
                fixture.selection = new ProjectLibrary.Selection("SELECTED", List.of("doc-1")),
            fixture -> fixture.query = "What is the monthly limit?",
            fixture -> fixture.tokenBudget++,
            fixture -> fixture.tokens++,
            fixture -> fixture.versions = List.of(version("doc-1", "version-2")),
            fixture ->
                fixture.chunks =
                    List.of(
                        chunk(
                            "chunk-1",
                            "project-1",
                            "doc-1",
                            "version-1",
                            "Limits",
                            "Daily",
                            3,
                            4,
                            TEXT + " Check the account status.",
                            0)),
            fixture -> fixture.omissions = List.of("doc-2 exceeded the evidence budget"));

    for (var change : changes) {
      var fixture = new SnapshotFixture();
      change.accept(fixture);
      assertNotEquals(original.digest(), fixture.signed().digest());
    }
    var fixture = new SnapshotFixture();
    fixture.query = "changed after approval";
    assertThrows(
        IllegalStateException.class,
        () -> ProjectLibrary.validateSnapshot(fixture.snapshot(original.digest())));
  }

  @Test
  void rejectsMissingOwnersInvalidStatesAndInvalidTokenAccounting() {
    assertThrows(IllegalStateException.class, () -> ProjectLibrary.validateSnapshot(null));
    assertAll(
        () -> assertInvalid(fixture -> fixture.projectId = null),
        () -> assertInvalid(fixture -> fixture.projectId = " "),
        () -> assertInvalid(fixture -> fixture.status = null),
        () -> assertInvalid(fixture -> fixture.status = "INDEXING"),
        () -> assertInvalid(fixture -> fixture.ownerType = null),
        () -> assertInvalid(fixture -> fixture.ownerType = "PROJECT"),
        () -> assertInvalid(fixture -> fixture.ownerId = null),
        () -> assertInvalid(fixture -> fixture.ownerId = " "),
        () -> assertInvalid(fixture -> fixture.query = null),
        () -> assertInvalid(fixture -> fixture.createdAt = null),
        () -> assertInvalid(fixture -> fixture.tokenBudget = -1),
        () -> assertInvalid(fixture -> fixture.tokens = -1),
        () -> assertInvalid(fixture -> fixture.tokens = fixture.tokenBudget + 1));
  }

  @Test
  void permitsEmptyOffAndDisabledSnapshotsButRejectsEvidenceAttachedToThem() {
    for (var status : List.of("OFF", "DISABLED")) {
      var fixture = new SnapshotFixture();
      fixture.status = status;
      fixture.selection = ProjectLibrary.Selection.off();
      assertThrows(
          IllegalStateException.class, () -> ProjectLibrary.validateSnapshot(fixture.signed()));
      fixture.chunks = List.of();
      assertThrows(
          IllegalStateException.class, () -> ProjectLibrary.validateSnapshot(fixture.signed()));
      fixture.versions = List.of();
      fixture.tokens = 0;
      assertDoesNotThrow(() -> ProjectLibrary.validateSnapshot(fixture.signed()));
    }
  }

  @Test
  void rejectsMissingAndDuplicateVersionReferences() {
    var invalidVersions =
        List.of(
            new ProjectLibrary.VersionRef(null, "v", "title", ORIGINAL_HASH, "parser-v1"),
            new ProjectLibrary.VersionRef(" ", "v", "title", ORIGINAL_HASH, "parser-v1"),
            new ProjectLibrary.VersionRef("d", null, "title", ORIGINAL_HASH, "parser-v1"),
            new ProjectLibrary.VersionRef("d", " ", "title", ORIGINAL_HASH, "parser-v1"),
            new ProjectLibrary.VersionRef("d", "v", null, ORIGINAL_HASH, "parser-v1"),
            new ProjectLibrary.VersionRef("d", "v", "title", ORIGINAL_HASH, null),
            new ProjectLibrary.VersionRef("d", "v", "title", null, "parser-v1"),
            new ProjectLibrary.VersionRef("d", "v", "title", "not-a-sha256", "parser-v1"));
    for (var version : invalidVersions) {
      assertInvalid(fixture -> fixture.versions = List.of(version));
    }
    assertAll(
        () ->
            assertInvalid(
                fixture ->
                    fixture.versions =
                        List.of(version("doc-1", "version-1"), version("doc-1", "version-2"))),
        () ->
            assertInvalid(
                fixture ->
                    fixture.versions =
                        List.of(version("doc-1", "version-1"), version("doc-2", "version-1"))));
  }

  @Test
  void rejectsCrossProjectEvidenceUnmatchedVersionsAndDuplicateChunks() {
    assertAll(
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c", "project-2", "doc-1", "version-1", "t", "s", 1, 1, TEXT, 0))),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c", "project-1", "doc-2", "version-1", "t", "s", 1, 1, TEXT, 0))),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c", "project-1", "doc-1", "version-2", "t", "s", 1, 1, TEXT, 0))),
        () -> assertInvalid(fixture -> fixture.versions = List.of()),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks = List.of(fixture.chunks.getFirst(), fixture.chunks.getFirst())),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c", "project-1", "doc-1", "version-1", null, "s", 1, 1, TEXT, 0))),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c", "project-1", "doc-1", "version-1", "t", null, 1, 1, TEXT, 0))),
        () ->
            assertInvalid(
                fixture ->
                    fixture.chunks =
                        List.of(
                            chunk(
                                "c",
                                "project-1",
                                "doc-1",
                                "version-1",
                                "t",
                                "s",
                                1,
                                1,
                                TEXT,
                                -1))));
  }

  @Test
  void freezesSnapshotEvidenceAndNormalizesMissingCollections() {
    var fixture = new SnapshotFixture();
    var versions = new ArrayList<>(fixture.versions);
    var chunks = new ArrayList<>(fixture.chunks);
    var omissions = new ArrayList<>(List.of("doc-2 omitted"));
    fixture.versions = versions;
    fixture.chunks = chunks;
    fixture.omissions = omissions;
    var snapshot = fixture.signed();

    versions.clear();
    chunks.clear();
    omissions.clear();

    assertDoesNotThrow(() -> ProjectLibrary.validateSnapshot(snapshot));
    assertEquals(1, snapshot.versions().size());
    assertEquals(1, snapshot.chunks().size());
    assertEquals(List.of("doc-2 omitted"), snapshot.omissions());
    assertAll(
        () -> assertThrows(UnsupportedOperationException.class, () -> snapshot.versions().clear()),
        () -> assertThrows(UnsupportedOperationException.class, () -> snapshot.chunks().clear()),
        () ->
            assertThrows(UnsupportedOperationException.class, () -> snapshot.omissions().clear()));

    fixture.selection = null;
    fixture.versions = null;
    fixture.chunks = null;
    fixture.omissions = null;
    var empty = fixture.signed();
    assertEquals(ProjectLibrary.Selection.auto(), empty.selection());
    assertTrue(empty.versions().isEmpty());
    assertTrue(empty.chunks().isEmpty());
    assertTrue(empty.omissions().isEmpty());
    assertDoesNotThrow(() -> ProjectLibrary.validateSnapshot(empty));
  }

  @Test
  void keepsLegacyConversationConstructionCompatibleAndCopiesDocumentEvidence() {
    var turn =
        new ConversationTurn(
            "turn-1",
            "conversation-1",
            1,
            "AUTO",
            "Explain limits",
            "PENDING",
            null,
            null,
            null,
            null,
            0,
            null,
            null,
            NOW,
            NOW);
    assertEquals(ProjectLibrary.Selection.auto(), turn.library());
    var explicit =
        new ConversationTurn(
            "turn-1",
            "conversation-1",
            1,
            "AUTO",
            "Explain limits",
            "PENDING",
            null,
            null,
            null,
            null,
            0,
            null,
            null,
            NOW,
            NOW,
            ProjectLibrary.Selection.off());
    assertEquals(ProjectLibrary.Selection.off(), explicit.library());
    var defaulted =
        new ConversationTurn(
            "turn-1",
            "conversation-1",
            1,
            "AUTO",
            "Explain limits",
            "PENDING",
            null,
            null,
            null,
            null,
            0,
            null,
            null,
            NOW,
            NOW,
            null);
    assertEquals(turn.library(), defaulted.library());

    var legacyResult = new ConversationTurn.Result("ANSWER", null, "answer", null, null, null);
    assertTrue(legacyResult.evidence().isEmpty());
    assertTrue(legacyResult.metrics().isEmpty());
    assertTrue(legacyResult.documentEvidence().isEmpty());
    var evidence = new ArrayList<>(new SnapshotFixture().chunks);
    var result =
        new ConversationTurn.Result("ANSWER", null, "answer", null, List.of(), Map.of(), evidence);
    evidence.clear();
    assertEquals(1, result.documentEvidence().size());
    assertThrows(UnsupportedOperationException.class, () -> result.documentEvidence().clear());
    assertTrue(
        new ConversationTurn.Result("ANSWER", null, "answer", null, null, null, null)
            .documentEvidence()
            .isEmpty());
  }

  private static void assertInvalid(Consumer<SnapshotFixture> change) {
    var fixture = new SnapshotFixture();
    change.accept(fixture);
    var snapshot = fixture.signed();
    assertThrows(IllegalStateException.class, () -> ProjectLibrary.validateSnapshot(snapshot));
  }

  private static ProjectLibrary.VersionRef version(String documentId, String versionId) {
    return new ProjectLibrary.VersionRef(
        documentId, versionId, "Limits", ORIGINAL_HASH, "parser-v1");
  }

  private static ProjectLibrary.Chunk chunk(
      String id,
      String projectId,
      String documentId,
      String versionId,
      String title,
      String section,
      int start,
      int end,
      String text,
      int ordinal) {
    return new ProjectLibrary.Chunk(
        id,
        projectId,
        documentId,
        versionId,
        title,
        section,
        start,
        end,
        text,
        ProjectLibrary.sha256(text),
        ordinal);
  }

  private static final class SnapshotFixture {
    private String ownerType = "TURN";
    private String ownerId = "turn-1";
    private String projectId = "project-1";
    private String status = "AVAILABLE";
    private ProjectLibrary.Selection selection = ProjectLibrary.Selection.auto();
    private String query = "Explain the daily limit";
    private List<ProjectLibrary.VersionRef> versions = List.of(version("doc-1", "version-1"));
    private List<ProjectLibrary.Chunk> chunks =
        List.of(
            chunk("chunk-1", "project-1", "doc-1", "version-1", "Limits", "Daily", 3, 4, TEXT, 0));
    private int tokenBudget = 1000;
    private int tokens = 20;
    private List<String> omissions = List.of();
    private Instant createdAt = NOW;
    private String reason = "retrieved for question";

    private ProjectLibrary.Snapshot signed() {
      return snapshot(ProjectLibrary.snapshotDigest(snapshot("")));
    }

    private ProjectLibrary.Snapshot snapshot(String digest) {
      return new ProjectLibrary.Snapshot(
          ownerType,
          ownerId,
          projectId,
          status,
          selection,
          query,
          versions,
          chunks,
          tokenBudget,
          tokens,
          omissions,
          digest,
          createdAt,
          reason);
    }
  }
}
