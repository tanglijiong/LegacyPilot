package io.legacypilot.server.api;

import io.legacypilot.domain.conversation.Conversation;
import io.legacypilot.domain.conversation.ConversationTurn;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.server.service.ConversationService;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/conversations")
public final class ConversationController {

  private final ConversationService conversations;

  public ConversationController(ConversationService conversations) {
    this.conversations = conversations;
  }

  @PostMapping
  public ResponseEntity<Conversation> create(@RequestBody(required = false) CreateRequest request) {
    var result = conversations.create(request == null ? null : request.projectId());
    return ResponseEntity.created(java.net.URI.create("/api/v1/conversations/" + result.id()))
        .body(result);
  }

  @GetMapping
  public List<Conversation> list() {
    return conversations.list();
  }

  @PatchMapping("/{id}")
  public Conversation bind(@PathVariable String id, @RequestBody CreateRequest request) {
    if (request.projectId() == null || request.projectId().isBlank()) {
      throw new IllegalArgumentException("projectId is required");
    }
    return conversations.bind(id, request.projectId());
  }

  @GetMapping("/{id}/turns")
  public List<ConversationTurn> turns(
      @PathVariable String id,
      @RequestParam(defaultValue = "0") long after,
      @RequestParam(defaultValue = "100") int limit) {
    if (after < 0 || limit < 1 || limit > 200) {
      throw new IllegalArgumentException("Invalid conversation page");
    }
    return conversations.turns(id, after, limit);
  }

  @PostMapping("/{id}/turns")
  public ResponseEntity<ConversationTurn> accept(
      @PathVariable String id,
      @RequestBody TurnRequest request,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return ResponseEntity.accepted()
        .body(
            conversations.accept(
                id,
                request.preference() == null ? "AUTO" : request.preference(),
                request.content(),
                key,
                authentication.getName(),
                request.library()));
  }

  public record CreateRequest(String projectId) {}

  public record TurnRequest(String content, String preference, ProjectLibrary.Selection library) {
    public TurnRequest(String content, String preference) {
      this(content, preference, null);
    }
  }
}
