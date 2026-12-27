package io.legacypilot.server.api;

import io.legacypilot.application.service.GetRunStatusUseCase;
import io.legacypilot.application.service.GetTaskUseCase;
import io.legacypilot.domain.library.ProjectLibrary.Snapshot;
import io.legacypilot.persistence.JdbcConversationRepository;
import io.legacypilot.server.service.ProjectLibraryService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class LibraryUsageController {

  private final ProjectLibraryService library;

  private final JdbcConversationRepository conversations;

  private final GetRunStatusUseCase runs;

  private final GetTaskUseCase tasks;

  public LibraryUsageController(
      ProjectLibraryService library,
      JdbcConversationRepository conversations,
      GetRunStatusUseCase runs,
      GetTaskUseCase tasks) {
    this.library = library;
    this.conversations = conversations;
    this.runs = runs;
    this.tasks = tasks;
  }

  @GetMapping("/api/v1/conversations/{conversation}/turns/{turn}/library-usage")
  public ResponseEntity<Snapshot> turn(
      @PathVariable String conversation, @PathVariable String turn) {
    if (!conversations.turn(turn).conversationId().equals(conversation)) {
      throw new IllegalArgumentException("资料使用记录不属于当前会话");
    }
    return ResponseEntity.of(library.snapshot("TURN", turn));
  }

  @GetMapping("/api/v1/runs/{run}/library-usage")
  public ResponseEntity<Snapshot> run(@PathVariable String run) {
    var task = tasks.get(runs.get(run).taskId().value());
    return ResponseEntity.of(
        library
            .snapshot("RUN", run)
            .map(
                value -> {
                  if (!value.projectId().equals(task.projectId().value())) {
                    throw new IllegalStateException("任务资料项目不一致");
                  }
                  return value;
                }));
  }
}
