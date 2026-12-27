package io.legacypilot.domain.conversation;

import java.time.Instant;

/** A conversation can exist before a project or task is selected. */
public record Conversation(
    String id, String title, String projectId, Instant createdAt, Instant updatedAt) {}
