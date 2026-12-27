package io.legacypilot.runtime;

import io.legacypilot.model.ModelUsage;
import java.time.Instant;
import java.util.Objects;

public record AgentCheckpoint(
    String runId,
    RuntimeStatus status,
    ChangePlan plan,
    int steps,
    int retries,
    ModelUsage usage,
    Instant startedAt,
    Instant updatedAt,
    AgentAction pendingAction,
    String lastFailedDigest,
    int repeatedFailures,
    String observation,
    java.util.List<String> progressHistory) {

  public AgentCheckpoint(
      String runId,
      RuntimeStatus status,
      ChangePlan plan,
      int steps,
      int retries,
      ModelUsage usage,
      Instant startedAt,
      Instant updatedAt,
      AgentAction pendingAction,
      String lastFailedDigest,
      int repeatedFailures,
      String observation) {
    this(
        runId,
        status,
        plan,
        steps,
        retries,
        usage,
        startedAt,
        updatedAt,
        pendingAction,
        lastFailedDigest,
        repeatedFailures,
        observation,
        java.util.List.of());
  }

  public AgentCheckpoint {
    progressHistory =
        progressHistory == null ? java.util.List.of() : java.util.List.copyOf(progressHistory);
    Objects.requireNonNull(runId);
    Objects.requireNonNull(status);
    Objects.requireNonNull(usage);
    Objects.requireNonNull(startedAt);
    Objects.requireNonNull(updatedAt);
    lastFailedDigest = Objects.requireNonNullElse(lastFailedDigest, "");
    observation = Objects.requireNonNullElse(observation, "");
    if (runId.isBlank() || steps < 0 || retries < 0 || repeatedFailures < 0) {
      throw new IllegalArgumentException("checkpoint is invalid");
    }
  }
}
