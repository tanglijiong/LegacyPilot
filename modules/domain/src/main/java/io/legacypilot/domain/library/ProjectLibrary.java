package io.legacypilot.domain.library;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Immutable documents and evidence. Library content never authorizes an execution. */
public final class ProjectLibrary {

  private ProjectLibrary() {}

  public static boolean requiresLatestDocuments(String request) {
    return request != null
        && (request.matches("(?s).*(刚上传|新上传|刚更新|最新|新版).{0,48}(规范|文档|资料|需求说明|说明书|手册|接口说明).*")
            || request.matches("(?s).*(规范|文档|资料|需求说明|说明书|手册|接口说明).{0,48}(刚上传|新上传|刚更新|最新|新版).*"));
  }

  public static boolean requiresDocuments(String request) {
    return requiresLatestDocuments(request)
        || (request != null
            && request.matches("(?s).*(按|依据|根据|遵照|参考|对照|比较).{0,48}(规范|文档|资料|需求说明|说明书|手册|接口说明).*"));
  }

  public static String sha256(String text) {
    return sha256(text.getBytes(StandardCharsets.UTF_8));
  }

  public static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  public static String snapshotDigest(Snapshot value) {
    var out = new StringBuilder("library-snapshot-v1");
    field(out, value.projectId());
    field(out, value.status());
    field(out, value.selection().mode());
    field(out, value.selection().documentIds().size());
    value.selection().documentIds().forEach(id -> field(out, id));
    field(out, value.query());
    field(out, value.tokenBudget());
    field(out, value.tokens());
    field(out, value.versions().size());
    for (var version : value.versions()) {
      field(out, version.documentId());
      field(out, version.versionId());
      field(out, version.title());
      field(out, version.originalSha256());
      field(out, version.parserVersion());
    }
    field(out, value.chunks().size());
    for (var chunk : value.chunks()) {
      field(out, chunk.id());
      field(out, chunk.projectId());
      field(out, chunk.documentId());
      field(out, chunk.versionId());
      field(out, chunk.title());
      field(out, chunk.section());
      field(out, chunk.startLine());
      field(out, chunk.endLine());
      field(out, chunk.text());
      field(out, chunk.sha256());
      field(out, chunk.ordinal());
    }
    field(out, value.omissions().size());
    value.omissions().forEach(x -> field(out, x));
    return sha256(out.toString());
  }

  private static void field(StringBuilder out, Object value) {
    var text = String.valueOf(value);
    out.append(text.length()).append(':').append(text);
  }

  public static void validateSnapshot(Snapshot value) {
    if (value == null
        || value.projectId() == null
        || value.projectId().isBlank()
        || value.status() == null
        || !Set.of("AVAILABLE", "OFF", "DISABLED").contains(value.status())
        || value.ownerType() == null
        || !Set.of("TURN", "RUN").contains(value.ownerType())
        || value.ownerId() == null
        || value.ownerId().isBlank()
        || value.query() == null
        || value.createdAt() == null
        || value.tokenBudget() < 0
        || value.tokens() < 0
        || value.tokens() > value.tokenBudget()
        || (!value.status().equals("AVAILABLE")
            && (!value.chunks().isEmpty() || !value.versions().isEmpty()))
        || !snapshotDigest(value).equals(value.digest())) {
      throw new IllegalStateException("资料快照缺失或摘要不一致");
    }
    var documentIds = new java.util.HashSet<String>();
    var versionIds = new java.util.HashSet<String>();
    for (var version : value.versions()) {
      if (version.documentId() == null
          || version.documentId().isBlank()
          || version.versionId() == null
          || version.versionId().isBlank()
          || version.title() == null
          || version.parserVersion() == null
          || version.originalSha256() == null
          || !version.originalSha256().matches("[a-f0-9]{64}")
          || !documentIds.add(version.documentId())
          || !versionIds.add(version.versionId())) {
        throw new IllegalStateException("资料快照包含无效或重复的版本");
      }
    }
    var chunkIds = new java.util.HashSet<String>();
    for (var chunk : value.chunks()) {
      if (!chunkIds.add(chunk.id())
          || chunk.title() == null
          || chunk.section() == null
          || chunk.ordinal() < 0
          || !value.projectId().equals(chunk.projectId())
          || !sha256(chunk.text()).equals(chunk.sha256())
          || value.versions().stream()
              .noneMatch(
                  v ->
                      v.documentId().equals(chunk.documentId())
                          && v.versionId().equals(chunk.versionId()))) {
        throw new IllegalStateException("资料快照片段的项目、版本或原文摘要不一致");
      }
    }
  }

  public record Selection(String mode, List<String> documentIds) {

    public Selection {
      mode = mode == null ? "AUTO" : mode;
      documentIds = documentIds == null ? List.of() : documentIds;
      if (!Set.of("AUTO", "SELECTED", "OFF").contains(mode)
          || documentIds.size() > 200
          || documentIds.stream().anyMatch(id -> id == null || id.isBlank())
          || (mode.equals("SELECTED") && documentIds.isEmpty())) {
        throw new IllegalArgumentException("请选择有效的资料使用方式和资料条目");
      }
      if (!mode.equals("SELECTED") && !documentIds.isEmpty()) {
        throw new IllegalArgumentException("只有限定资料时才可以提交资料 ID");
      }
      documentIds = List.copyOf(documentIds);
    }

    public static Selection auto() {
      return new Selection("AUTO", List.of());
    }

    public static Selection off() {
      return new Selection("OFF", List.of());
    }
  }

  public record Document(
      String id,
      String projectId,
      String title,
      String filename,
      List<String> tags,
      boolean enabled,
      boolean deleted,
      long version,
      String currentVersionId,
      String sourceRoot,
      String sourcePath,
      String createdBy,
      Instant createdAt,
      Instant updatedAt,
      String status,
      String error) {

    public Document {
      tags = tags == null ? List.of() : List.copyOf(tags);
    }
  }

  public record Version(
      String id,
      String projectId,
      String documentId,
      long number,
      String status,
      String filename,
      long bytes,
      String originalSha256,
      String text,
      String textSha256,
      String parserVersion,
      String error,
      Instant createdAt,
      Instant updatedAt,
      List<String> warnings) {
    public Version {
      warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public Version(
        String id,
        String projectId,
        String documentId,
        long number,
        String status,
        String filename,
        long bytes,
        String originalSha256,
        String text,
        String textSha256,
        String parserVersion,
        String error,
        Instant createdAt,
        Instant updatedAt) {
      this(
          id,
          projectId,
          documentId,
          number,
          status,
          filename,
          bytes,
          originalSha256,
          text,
          textSha256,
          parserVersion,
          error,
          createdAt,
          updatedAt,
          List.of());
    }
  }

  public record Chunk(
      String id,
      String projectId,
      String documentId,
      String versionId,
      String title,
      String section,
      int startLine,
      int endLine,
      String text,
      String sha256,
      int ordinal) {

    public Chunk {
      if (id == null
          || projectId == null
          || documentId == null
          || versionId == null
          || text == null
          || startLine < 1
          || endLine < startLine
          || !ProjectLibrary.sha256(text).equals(sha256)) {
        throw new IllegalArgumentException("资料片段或原文摘要无效");
      }
    }
  }

  public record VersionRef(
      String documentId,
      String versionId,
      String title,
      String originalSha256,
      String parserVersion) {}

  public record Snapshot(
      String ownerType,
      String ownerId,
      String projectId,
      String status,
      Selection selection,
      String query,
      List<VersionRef> versions,
      List<Chunk> chunks,
      int tokenBudget,
      int tokens,
      List<String> omissions,
      String digest,
      Instant createdAt,
      String reason) {

    public Snapshot {
      versions = versions == null ? List.of() : List.copyOf(versions);
      chunks = chunks == null ? List.of() : List.copyOf(chunks);
      omissions = omissions == null ? List.of() : List.copyOf(omissions);
      selection = selection == null ? Selection.auto() : selection;
    }
  }

  public record Settings(boolean enabled, long version, int documentCount, long storedBytes) {}

  public record Job(
      String id,
      String projectId,
      String documentId,
      String versionId,
      String status,
      int attempts,
      String error,
      Instant createdAt,
      Instant updatedAt) {}

  public record ImportResult(Document document, Version version, Job job) {}

  public record Candidate(
      String id, String relativePath, long bytes, String status, String sha256) {}

  public record Preview(
      String id, String projectId, String root, List<Candidate> candidates, Instant expiresAt) {

    public Preview {
      candidates = List.copyOf(candidates);
    }
  }
}
