package io.legacypilot.server.service;

import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.application.error.SourceAccessException;
import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.application.port.SourceFileReader;
import io.legacypilot.application.port.SourceFileReader.SourceReadRequest;
import io.legacypilot.application.port.SourceFileReader.SourceSnippet;
import io.legacypilot.application.port.TaskRepository;
import io.legacypilot.application.port.TaskRunRepository;
import io.legacypilot.application.port.WorkspaceService;
import io.legacypilot.application.service.ReadProjectSourceUseCase;
import io.legacypilot.domain.project.Project;
import io.legacypilot.domain.project.ProjectId;
import io.legacypilot.domain.run.RunId;
import io.legacypilot.observability.ReportStore;
import io.legacypilot.workspace.WorkspaceException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/** Read-only, project-bound views for a connected MCP server. No model or execution is invoked. */
@Service
public final class ProjectMcpReadService {

  private static final int MAX_SEARCH_FILES = 40;
  private static final int MAX_SEARCH_LINES = 2000;
  private static final int MAX_EXCERPT_CHARACTERS = 4000;
  private static final int MAX_SEARCH_CHARACTERS = 32000;
  private static final int MAX_SOURCE_CHARACTERS = 16000;
  private static final Set<String> EXCLUDED_DIRECTORIES =
      Set.of(
          ".git",
          ".legacy-pilot",
          "node_modules",
          "target",
          "vendor",
          "dist",
          "build",
          ".venv",
          "venv",
          "__pycache__",
          ".gradle",
          ".idea",
          ".next");

  private final ProjectRepository projects;
  private final SourceFileReader sourceFiles;
  private final WorkspaceService workspaces;
  private final ReadProjectSourceUseCase source;
  private final SourceAccessAudit audit;
  private final TaskRunRepository runs;
  private final TaskRepository tasks;
  private final ReportStore reports;

  public ProjectMcpReadService(
      ProjectRepository projects,
      SourceFileReader sourceFiles,
      WorkspaceService workspaces,
      ReadProjectSourceUseCase source,
      SourceAccessAudit audit,
      TaskRunRepository runs,
      TaskRepository tasks,
      ReportStore reports) {
    this.projects = projects;
    this.sourceFiles = sourceFiles;
    this.workspaces = workspaces;
    this.source = source;
    this.audit = audit;
    this.runs = runs;
    this.tasks = tasks;
    this.reports = reports;
  }

  public ProjectInfo info(String projectId) {
    var project = workspaces.snapshot(project(projectId));
    var location = project.source().value();
    if (location.regionMatches(true, 0, "https://", 0, 8)
        || location.regionMatches(true, 0, "http://", 0, 7)) {
      location = java.net.URI.create(location).getPath();
    }
    location = location.replace('\\', '/').replaceAll("/+$", "");
    var name = location.substring(location.lastIndexOf('/') + 1).replaceAll("[\\r\\n\\t]", "_");
    if (name.isBlank() || name.contains(":")) {
      name = "LegacyPilot project";
    }
    return new ProjectInfo(
        projectId,
        name.substring(0, Math.min(name.length(), 200)),
        project.baseRevision().value(),
        project.workspaceMode().name(),
        List.of("source-search", "source-read", "verification-read"));
  }

  public SourceSearch search(String projectId, String query, int limit, String actor) {
    if (query == null
        || query.isBlank()
        || query.length() > 256
        || query.chars().anyMatch(Character::isISOControl)
        || limit < 1
        || limit > 10) {
      throw new IllegalArgumentException("Source query must be 1..256 characters and limit 1..10");
    }
    var terms =
        Arrays.stream(query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_]+"))
            .filter(term -> term.length() >= 2)
            .distinct()
            .toList();
    if (terms.isEmpty()) {
      throw new IllegalArgumentException(
          "Source query must contain a term of at least 2 characters");
    }
    var project = workspaces.snapshot(project(projectId));
    var paths =
        sourceFiles.paths(project).stream()
            .filter(ProjectMcpReadService::textPath)
            .sorted(
                Comparator.<String>comparingInt(path -> score(path, terms))
                    .reversed()
                    .thenComparing(path -> path))
            .toList();
    boolean truncated = paths.size() > MAX_SEARCH_FILES;
    var ranked = new ArrayList<Scored>();
    for (var path : paths.stream().limit(MAX_SEARCH_FILES).toList()) {
      try {
        var head = readSnapshot(project, path, 1, actor);
        var view =
            readSnapshot(project, path, Math.min(head.totalLines(), MAX_SEARCH_LINES), actor);
        truncated |= view.totalLines() > MAX_SEARCH_LINES;
        var lines = view.content().split("\n", -1);
        for (int start = 0; start < lines.length; start += 60) {
          int end = Math.min(lines.length, start + 60);
          var excerpt = String.join("\n", Arrays.copyOfRange(lines, start, end));
          while (excerpt.length() > MAX_EXCERPT_CHARACTERS && end > start + 1) {
            end--;
            excerpt = String.join("\n", Arrays.copyOfRange(lines, start, end));
          }
          truncated |= end < Math.min(lines.length, start + 60);
          if (excerpt.length() > MAX_EXCERPT_CHARACTERS) {
            truncated = true;
            continue;
          }
          var relevance = score(path, terms) * 3 + score(excerpt, terms);
          if (relevance > 0) {
            ranked.add(
                new Scored(
                    relevance,
                    new SourceMatch(
                        path, start + 1, end, excerpt, view.contentSha256(), sha256(excerpt))));
          }
        }
      } catch (SourceAccessException exception) {
        // Binary, over-limit and symbolic-link blobs remain unreadable through this surface.
        truncated = true;
      }
    }
    var selected = new ArrayList<SourceMatch>();
    int characters = 0;
    for (var item :
        ranked.stream().sorted(Comparator.comparingInt(Scored::score).reversed()).toList()) {
      if (selected.size() >= limit
          || characters + item.match().excerpt().length() > MAX_SEARCH_CHARACTERS) {
        truncated = true;
        continue;
      }
      selected.add(item.match());
      characters += item.match().excerpt().length();
    }
    return new SourceSearch(projectId, project.baseRevision().value(), query, selected, truncated);
  }

  public SourceSnippet read(
      String projectId, String revision, String path, int startLine, int endLine, String actor) {
    var request = new SourceReadRequest(revision, path, startLine, endLine, 0, false);
    return audited(
        projectId,
        request,
        actor,
        () -> {
          if (revision == null || !revision.matches("[0-9a-fA-F]{40}")) {
            throw new IllegalArgumentException(
                "Source revision must be a full 40-character Git id");
          }
          if (!textPath(path)) {
            throw new SourceAccessException(
                SourceAccessException.Reason.INVALID_PATH,
                "Source path is not an eligible text file");
          }
          if (startLine < 1 || endLine < startLine || (long) endLine - startLine + 1 > 200) {
            throw new IllegalArgumentException("Source range must contain 1..200 lines");
          }
          var result = source.read(projectId, request);
          if (result.content().length() > MAX_SOURCE_CHARACTERS) {
            throw new SourceAccessException(
                SourceAccessException.Reason.RANGE_TOO_LARGE,
                "Source range exceeds 16000 characters; request fewer lines");
          }
          return result;
        });
  }

  public VerificationView verification(String projectId, String runId) {
    project(projectId);
    var run =
        runs.findById(new RunId(runId))
            .orElseThrow(() -> new ResourceNotFoundException("project run", runId));
    var task =
        tasks
            .findById(run.taskId())
            .filter(value -> value.projectId().value().equals(projectId))
            .orElseThrow(() -> new ResourceNotFoundException("project run", runId));
    var report =
        reports
            .load(runId)
            .orElseThrow(() -> new ResourceNotFoundException("project verification report", runId));
    var checks =
        report.verification().stream()
            .limit(100)
            .map(
                value ->
                    Map.of(
                        "name", bounded(value.getOrDefault("name", "check")),
                        "status", bounded(value.getOrDefault("status", "unknown"))))
            .toList();
    return new VerificationView(projectId, runId, report.status(), task.mode().name(), checks);
  }

  private SourceSnippet readSnapshot(Project project, String path, int endLine, String actor) {
    var request = new SourceReadRequest(project.baseRevision().value(), path, 1, endLine, 0, false);
    return audited(project.id().value(), request, actor, () -> sourceFiles.read(project, request));
  }

  private SourceSnippet audited(
      String projectId,
      SourceReadRequest request,
      String actor,
      Supplier<SourceSnippet> operation) {
    try {
      var result = operation.get();
      audit.record(
          "ALLOWED",
          actor,
          projectId,
          request.revision(),
          request.path(),
          result.startLine(),
          result.endLine(),
          false,
          "-");
      return result;
    } catch (SourceAccessException exception) {
      denied(projectId, request, actor, exception.reason().name());
      throw exception;
    } catch (IllegalArgumentException exception) {
      denied(projectId, request, actor, "INVALID_REQUEST");
      throw exception;
    } catch (ResourceNotFoundException exception) {
      denied(projectId, request, actor, "PROJECT_NOT_FOUND");
      throw exception;
    } catch (WorkspaceException exception) {
      denied(projectId, request, actor, "READ_FAILED");
      throw exception;
    }
  }

  private void denied(String projectId, SourceReadRequest request, String actor, String reason) {
    audit.record(
        "DENIED",
        actor,
        projectId,
        request.revision(),
        request.path(),
        request.startLine(),
        request.endLine(),
        false,
        reason);
  }

  private Project project(String projectId) {
    return projects
        .findById(new ProjectId(projectId))
        .orElseThrow(() -> new ResourceNotFoundException("Project", projectId));
  }

  private static boolean textPath(String path) {
    if (path == null
        || path.isBlank()
        || path.length() > 4096
        || path.startsWith("/")
        || path.indexOf('\\') >= 0
        || path.chars().anyMatch(Character::isISOControl)) {
      return false;
    }
    var lower = path.toLowerCase(Locale.ROOT);
    if (Arrays.stream(lower.split("/"))
        .anyMatch(part -> part.equals("..") || EXCLUDED_DIRECTORIES.contains(part))) {
      return false;
    }
    return !lower.contains(".env")
        && !lower.contains("credentials")
        && !lower.endsWith(".pem")
        && !lower.endsWith(".key")
        && lower.matches(
            ".*\\.(java|kt|py|js|jsx|ts|tsx|json|yaml|yml|xml|md|txt|sql|properties|html|css|go|rs|sh)$");
  }

  private static int score(String text, List<String> terms) {
    var lower = text.toLowerCase(Locale.ROOT);
    return terms.stream()
        .filter(lower::contains)
        .mapToInt(term -> Math.min(12, term.length()))
        .sum();
  }

  private static String bounded(String value) {
    return value.substring(0, Math.min(value.length(), 200)).replaceAll("[\\r\\n\\t]", "_");
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  public record ProjectInfo(
      String projectId,
      String name,
      String revision,
      String workspaceMode,
      List<String> capabilities) {
    public ProjectInfo {
      capabilities = List.copyOf(capabilities);
    }
  }

  public record SourceSearch(
      String projectId,
      String revision,
      String query,
      List<SourceMatch> results,
      boolean truncated) {
    public SourceSearch {
      results = List.copyOf(results);
    }
  }

  public record SourceMatch(
      String path,
      int startLine,
      int endLine,
      String excerpt,
      String contentSha256,
      String excerptSha256) {}

  public record VerificationView(
      String projectId,
      String runId,
      String status,
      String taskMode,
      List<Map<String, String>> checks) {
    public VerificationView {
      checks = checks.stream().map(Map::copyOf).toList();
    }

    @Override
    public List<Map<String, String>> checks() {
      return checks.stream().map(Map::copyOf).toList();
    }
  }

  private record Scored(int score, SourceMatch match) {}
}
