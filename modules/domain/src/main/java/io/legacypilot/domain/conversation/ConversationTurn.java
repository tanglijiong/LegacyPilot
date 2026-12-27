package io.legacypilot.domain.conversation;

import io.legacypilot.domain.library.ProjectLibrary;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public record ConversationTurn(
    String id,
    String conversationId,
    long sequence,
    String preference,
    String content,
    String status,
    Result result,
    String taskId,
    String runId,
    String error,
    int attempts,
    String owner,
    Instant leaseExpiresAt,
    Instant createdAt,
    Instant updatedAt,
    ProjectLibrary.Selection library) {

  public ConversationTurn {
    library = library == null ? ProjectLibrary.Selection.auto() : library;
  }

  public ConversationTurn(
      String id,
      String conversationId,
      long sequence,
      String preference,
      String content,
      String status,
      Result result,
      String taskId,
      String runId,
      String error,
      int attempts,
      String owner,
      Instant leaseExpiresAt,
      Instant createdAt,
      Instant updatedAt) {
    this(
        id,
        conversationId,
        sequence,
        preference,
        content,
        status,
        result,
        taskId,
        runId,
        error,
        attempts,
        owner,
        leaseExpiresAt,
        createdAt,
        updatedAt,
        ProjectLibrary.Selection.auto());
  }

  public record Citation(
      String id,
      String path,
      String symbol,
      int startLine,
      int endLine,
      String excerpt,
      String revision,
      String excerptSha256) {}

  public record Result(
      String kind,
      String taskMode,
      String answer,
      String reason,
      List<Citation> evidence,
      Map<String, String> metrics,
      List<ProjectLibrary.Chunk> documentEvidence) {

    public Result(
        String kind,
        String taskMode,
        String answer,
        String reason,
        List<Citation> evidence,
        Map<String, String> metrics) {
      this(kind, taskMode, answer, reason, evidence, metrics, List.of());
    }

    public Result {
      evidence = evidence == null ? List.of() : List.copyOf(evidence);
      metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
      documentEvidence = documentEvidence == null ? List.of() : List.copyOf(documentEvidence);
    }
  }
}
