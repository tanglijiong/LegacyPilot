package io.legacypilot.server.api;

import io.legacypilot.domain.library.ProjectLibrary.Document;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Job;
import io.legacypilot.domain.library.ProjectLibrary.Preview;
import io.legacypilot.domain.library.ProjectLibrary.Settings;
import io.legacypilot.domain.library.ProjectLibrary.Version;
import io.legacypilot.server.service.ProjectLibraryService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/projects/{project}/library")
public final class ProjectLibraryController {

  private final ProjectLibraryService library;

  public ProjectLibraryController(ProjectLibraryService library) {
    this.library = library;
  }

  @GetMapping("/documents")
  public List<Document> list(
      @PathVariable String project,
      @RequestParam(required = false) String query,
      @RequestParam(required = false) String status) {
    return library.list(project, query, status);
  }

  @GetMapping("/catalog")
  public ProjectLibraryService.Catalog catalog(@PathVariable String project) {
    return library.catalog(project);
  }

  @GetMapping("/search")
  public ProjectLibraryService.SearchResult search(
      @PathVariable String project,
      @RequestParam String query,
      @RequestParam(defaultValue = "5") int limit) {
    return library.search(project, query, limit);
  }

  @GetMapping("/documents/{document}/versions/{version}/text")
  public ProjectLibraryService.VersionText text(
      @PathVariable String project,
      @PathVariable String document,
      @PathVariable String version,
      @RequestParam(defaultValue = "1") int startLine,
      @RequestParam(defaultValue = "80") int endLine,
      @RequestParam(defaultValue = "16000") int maxChars) {
    return library.text(project, document, version, startLine, endLine, maxChars);
  }

  @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<ImportResult> upload(
      @PathVariable String project,
      @RequestParam("file") MultipartFile file,
      @RequestParam(required = false) String title,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return ResponseEntity.accepted()
        .body(
            library.upload(
                project,
                null,
                file.getOriginalFilename(),
                bytes(file),
                title,
                null,
                null,
                null,
                authentication.getName(),
                key));
  }

  @GetMapping("/documents/{document}")
  public Document get(@PathVariable String project, @PathVariable String document) {
    return library.get(project, document);
  }

  public record Update(String title, List<String> tags, Boolean enabled, long expectedVersion) {
    public Update {
      tags = tags == null ? null : List.copyOf(tags);
    }
  }

  @PatchMapping("/documents/{document}")
  public Document update(
      @PathVariable String project,
      @PathVariable String document,
      @RequestBody Update update,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return library.update(
        project,
        document,
        update.title(),
        update.tags(),
        update.enabled(),
        update.expectedVersion(),
        authentication.getName(),
        key);
  }

  @DeleteMapping("/documents/{document}")
  public Document delete(
      @PathVariable String project,
      @PathVariable String document,
      @RequestParam long expectedVersion,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return library.delete(project, document, expectedVersion, authentication.getName(), key);
  }

  @GetMapping("/documents/{document}/versions")
  public List<Version> versions(@PathVariable String project, @PathVariable String document) {
    return library.versions(project, document).stream()
        .map(
            v ->
                new Version(
                    v.id(),
                    v.projectId(),
                    v.documentId(),
                    v.number(),
                    v.status(),
                    v.filename(),
                    v.bytes(),
                    v.originalSha256(),
                    "",
                    v.textSha256(),
                    v.parserVersion(),
                    v.error(),
                    v.createdAt(),
                    v.updatedAt(),
                    v.warnings()))
        .toList();
  }

  @GetMapping("/documents/{document}/versions/{version}")
  public Version version(
      @PathVariable String project, @PathVariable String document, @PathVariable String version) {
    return library.version(project, document, version);
  }

  @PostMapping(
      value = "/documents/{document}/versions",
      consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<ImportResult> replace(
      @PathVariable String project,
      @PathVariable String document,
      @RequestParam("file") MultipartFile file,
      @RequestParam long expectedVersion,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return ResponseEntity.accepted()
        .body(
            library.upload(
                project,
                document,
                file.getOriginalFilename(),
                bytes(file),
                null,
                expectedVersion,
                null,
                null,
                authentication.getName(),
                key));
  }

  @GetMapping("/documents/{document}/versions/{version}/original")
  public ResponseEntity<byte[]> original(
      @PathVariable String project, @PathVariable String document, @PathVariable String version) {
    var metadata = library.version(project, document, version);
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename(metadata.filename(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .header("X-Content-Type-Options", "nosniff")
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(library.original(project, document, version));
  }

  public record VersionRequest(long expectedVersion) {}

  @PostMapping("/documents/{document}/refresh")
  public ResponseEntity<ImportResult> refresh(
      @PathVariable String project,
      @PathVariable String document,
      @RequestBody VersionRequest request,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return ResponseEntity.accepted()
        .body(
            library.refresh(
                project, document, request.expectedVersion(), authentication.getName(), key));
  }

  @GetMapping("/settings")
  public Settings settings(@PathVariable String project) {
    return library.settings(project);
  }

  public record SettingsRequest(boolean enabled, long expectedVersion) {}

  @PatchMapping("/settings")
  public Settings settings(
      @PathVariable String project,
      @RequestBody SettingsRequest request,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return library.settings(
        project, request.enabled(), request.expectedVersion(), authentication.getName(), key);
  }

  public record PreviewRequest(String path) {}

  @PostMapping("/import-previews")
  public Preview preview(@PathVariable String project, @RequestBody PreviewRequest request) {
    return library.preview(project, request.path());
  }

  public record ImportRequest(String previewId, List<String> candidateIds) {
    public ImportRequest {
      candidateIds = candidateIds == null ? null : List.copyOf(candidateIds);
    }
  }

  @PostMapping("/imports")
  public List<ProjectLibraryService.BatchItem> imports(
      @PathVariable String project,
      @RequestBody ImportRequest request,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return library.importPreview(
        project, request.previewId(), request.candidateIds(), authentication.getName(), key);
  }

  @GetMapping("/jobs")
  public List<Job> jobs(
      @PathVariable String project, @RequestParam(required = false) String documentId) {
    return library.jobs(project, documentId);
  }

  @GetMapping("/jobs/{job}")
  public Job job(@PathVariable String project, @PathVariable String job) {
    return library.job(project, job);
  }

  @PostMapping("/jobs/{job}/retry")
  public Job retry(
      @PathVariable String project,
      @PathVariable String job,
      @RequestHeader("Idempotency-Key") String key,
      Authentication authentication) {
    return library.retry(project, job, authentication.getName(), key);
  }

  private static byte[] bytes(MultipartFile file) {
    if (file.getSize() <= 0 || file.getSize() > 10L * 1024 * 1024) {
      throw new IllegalArgumentException("资料不能为空，单文件最多 10 MiB");
    }
    try {
      return file.getBytes();
    } catch (IOException e) {
      throw new IllegalArgumentException("上传内容不可读取", e);
    }
  }
}
