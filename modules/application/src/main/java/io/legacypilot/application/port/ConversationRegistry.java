package io.legacypilot.application.port;

/** Validates conversation/project membership without depending on the web transport. */
public interface ConversationRegistry {

  void require(String conversationId, String projectId);

  void ensure(String conversationId, String projectId, String title);

  <T> T withExecutionSlot(
      String conversationId, String excludedRun, java.util.function.Supplier<T> action);
}
