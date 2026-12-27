package io.legacypilot.domain.memory;

import java.time.Instant;
import java.util.List;

/** Project-visible knowledge. Confirmation and evidence validation are separate properties. */
public record ProjectMemory(
    String id,
    String projectId,
    String kind,
    String topic,
    String status,
    long version,
    String content,
    String conditions,
    String revision,
    String verification,
    List<Source> sources,
    String createdBy,
    String confirmedBy,
    Instant createdAt,
    Instant updatedAt,
    Instant expiresAt) {
  public ProjectMemory {
    sources = List.copyOf(sources);
  }

  public record Source(
      String turnId,
      String runId,
      String evidenceId,
      String path,
      int startLine,
      int endLine,
      String revision,
      String sha256) {}

  public record Settings(boolean enabled, boolean automaticCandidates, long version) {}

  public record Item(
      String id,
      long version,
      String kind,
      String content,
      String conditions,
      String revision,
      List<Source> sources) {
    public Item {
      sources = List.copyOf(sources);
    }
  }

  public record Snapshot(
      String turnId,
      String projectId,
      String status,
      List<Item> items,
      String reason,
      Instant createdAt) {
    public Snapshot {
      items = List.copyOf(items);
    }
  }

  public record Change(
      String kind,
      String topic,
      String content,
      String conditions,
      String sourceTurnId,
      String evidenceId,
      String runId,
      boolean suggested,
      long expectedVersion,
      String action,
      String scope) {
    public Change(
        String kind,
        String topic,
        String content,
        String conditions,
        String sourceTurnId,
        String evidenceId,
        String runId,
        boolean suggested,
        long expectedVersion,
        String action) {
      this(
          kind,
          topic,
          content,
          conditions,
          sourceTurnId,
          evidenceId,
          runId,
          suggested,
          expectedVersion,
          action,
          "PROJECT");
    }
  }

  public record Job(
      String id,
      String projectId,
      String sourceId,
      String state,
      int attempts,
      int calls,
      long elapsedMillis,
      long tokens,
      String owner,
      Instant leaseExpiresAt) {}
}
