package io.legacypilot.server.api;

import io.legacypilot.application.error.SourceAccessException;
import io.legacypilot.application.port.SourceFileReader.SourceSnippet;
import io.legacypilot.server.service.ProjectMcpReadService;
import io.legacypilot.server.service.ProjectMcpReadService.ProjectInfo;
import io.legacypilot.server.service.ProjectMcpReadService.SourceSearch;
import io.legacypilot.server.service.ProjectMcpReadService.VerificationView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/mcp")
public final class ProjectMcpController {

  private final ProjectMcpReadService reads;

  public ProjectMcpController(ProjectMcpReadService reads) {
    this.reads = reads;
  }

  @GetMapping("/info")
  ProjectInfo info(@PathVariable String projectId) {
    return reads.info(projectId);
  }

  @GetMapping("/source-search")
  SourceSearch search(
      @PathVariable String projectId,
      @RequestParam String query,
      @RequestParam(defaultValue = "5") int limit,
      Authentication authentication) {
    return reads.search(projectId, query, limit, actor(authentication));
  }

  @GetMapping("/source")
  SourceSnippet source(
      @PathVariable String projectId,
      @RequestParam String revision,
      @RequestParam String path,
      @RequestParam(defaultValue = "1") int startLine,
      @RequestParam(defaultValue = "1") int endLine,
      Authentication authentication) {
    return reads.read(projectId, revision, path, startLine, endLine, actor(authentication));
  }

  @GetMapping("/verification")
  VerificationView verification(@PathVariable String projectId, @RequestParam String runId) {
    return reads.verification(projectId, runId);
  }

  @ExceptionHandler(SourceAccessException.class)
  ResponseEntity<ProblemDetail> rejectedSource(SourceAccessException exception) {
    // Reads are audited by the service, including internal search reads. Avoid a second audit
    // through the general source endpoint's exception handler, which has a different URI shape.
    var status =
        switch (exception.reason()) {
          case INVALID_PATH -> HttpStatus.BAD_REQUEST;
          case REVISION_MISMATCH -> HttpStatus.CONFLICT;
          case FILE_NOT_FOUND -> HttpStatus.NOT_FOUND;
          case FILE_TOO_LARGE, RANGE_TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
          case SYMBOLIC_LINK, BINARY_FILE -> HttpStatus.UNPROCESSABLE_ENTITY;
          case READ_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    return ResponseEntity.status(status)
        .body(
            ApiProblems.create(
                status, "SOURCE_" + exception.reason().name(), exception.getMessage()));
  }

  private static String actor(Authentication authentication) {
    return authentication == null ? "anonymous" : authentication.getName();
  }
}
