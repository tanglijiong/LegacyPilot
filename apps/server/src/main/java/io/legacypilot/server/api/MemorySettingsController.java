package io.legacypilot.server.api;

import io.legacypilot.application.port.ProjectMemoryRepository;
import io.legacypilot.domain.memory.ProjectMemory.Settings;
import io.legacypilot.domain.memory.ProjectMemory.Snapshot;
import io.legacypilot.server.service.ProjectMemoryService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class MemorySettingsController {

  private final ProjectMemoryRepository repository;

  private final ProjectMemoryService service;

  public MemorySettingsController(
      ProjectMemoryRepository repository, ProjectMemoryService service) {
    this.repository = repository;
    this.service = service;
  }

  @GetMapping("/api/v1/projects/{project}/memory-settings")
  public Settings get(@PathVariable String project) {
    return repository.settings(project);
  }

  @PatchMapping("/api/v1/projects/{project}/memory-settings")
  public Settings update(
      @PathVariable String project,
      @RequestBody Settings value,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    return repository.settings(project, value, actor.getName(), key);
  }

  @GetMapping("/api/v1/conversations/{conversation}/turns/{turn}/memory-usage")
  public Snapshot usage(@PathVariable String conversation, @PathVariable String turn) {
    return service.usage(conversation, turn);
  }
}
