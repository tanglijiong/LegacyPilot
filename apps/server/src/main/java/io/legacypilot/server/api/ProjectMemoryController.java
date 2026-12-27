package io.legacypilot.server.api;

import io.legacypilot.application.port.ProjectMemoryRepository;
import io.legacypilot.domain.memory.ProjectMemory;
import io.legacypilot.domain.memory.ProjectMemory.Change;
import io.legacypilot.server.service.ProjectMemoryService;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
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
@RequestMapping("/api/v1/projects/{project}/memories")
public final class ProjectMemoryController {

  private final ProjectMemoryService service;

  private final ProjectMemoryRepository repository;

  public ProjectMemoryController(ProjectMemoryService service, ProjectMemoryRepository repository) {
    this.service = service;
    this.repository = repository;
  }

  @GetMapping
  public List<ProjectMemory> list(
      @PathVariable String project,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String query,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "100") int limit) {
    return service.list(project, status, query, offset, limit);
  }

  @PostMapping
  public ResponseEntity<ProjectMemory> create(
      @PathVariable String project,
      @RequestBody Change value,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    if (value.action() != null && !value.action().equals("SAVE")) {
      throw new IllegalArgumentException("Create requires SAVE");
    }
    var result = service.save(project, null, value, actor.getName(), key);
    return ResponseEntity.created(
            java.net.URI.create("/api/v1/projects/" + project + "/memories/" + result.id()))
        .body(result);
  }

  @GetMapping("/{id}")
  public ProjectMemory get(@PathVariable String project, @PathVariable String id) {
    return repository.get(project, id);
  }

  @GetMapping("/{id}/versions")
  public List<ProjectMemory> versions(@PathVariable String project, @PathVariable String id) {
    return repository.versions(project, id);
  }

  @GetMapping("/{id}/events")
  public List<Map<String, Object>> events(@PathVariable String project, @PathVariable String id) {
    return repository.events(project, id);
  }

  @PatchMapping("/{id}")
  public ProjectMemory update(
      @PathVariable String project,
      @PathVariable String id,
      @RequestBody Change value,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    if (value.action() != null && !java.util.Set.of("SAVE", "DISABLE").contains(value.action())) {
      throw new IllegalArgumentException("Invalid update operation");
    }
    return service.save(project, id, value, actor.getName(), key);
  }

  @PostMapping("/{id}/confirm")
  public ProjectMemory confirm(
      @PathVariable String project,
      @PathVariable String id,
      @RequestBody Version value,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    return action(project, id, "CONFIRM", value.expectedVersion(), actor.getName(), key);
  }

  @PostMapping("/{id}/reject")
  public ProjectMemory reject(
      @PathVariable String project,
      @PathVariable String id,
      @RequestBody Version value,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    return action(project, id, "REJECT", value.expectedVersion(), actor.getName(), key);
  }

  @DeleteMapping("/{id}")
  public ProjectMemory delete(
      @PathVariable String project,
      @PathVariable String id,
      @RequestParam long expectedVersion,
      @RequestHeader("Idempotency-Key") String key,
      Authentication actor) {
    return action(project, id, "DELETE", expectedVersion, actor.getName(), key);
  }

  private ProjectMemory action(
      String p, String id, String action, long version, String actor, String key) {
    return service.save(
        p,
        id,
        new Change(null, null, null, null, null, null, null, false, version, action),
        actor,
        key);
  }

  public record Version(long expectedVersion) {}
}
