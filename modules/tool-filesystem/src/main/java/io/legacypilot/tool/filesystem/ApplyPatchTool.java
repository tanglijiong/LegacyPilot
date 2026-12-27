package io.legacypilot.tool.filesystem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.tool.spi.AgentTool;
import io.legacypilot.tool.spi.Idempotency;
import io.legacypilot.tool.spi.JsonSchemas;
import io.legacypilot.tool.spi.RiskLevel;
import io.legacypilot.tool.spi.ToolContext;
import io.legacypilot.tool.spi.ToolDescriptor;
import io.legacypilot.tool.spi.ToolErrorCode;
import io.legacypilot.tool.spi.ToolFailureException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Set;

public final class ApplyPatchTool implements AgentTool {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final ToolDescriptor DESCRIPTOR =
      new ToolDescriptor(
          "apply_patch",
          "Atomically apply an approved digest-bound patch inside allowed workspace files.",
          JsonSchemas.parse(
              """
              {"type":"object","required":["path","expectedSha256","replacement"],
               "additionalProperties":false,"properties":{
               "path":{"type":"string","maxLength":4096},
               "expectedSha256":{"type":"string","pattern":"[0-9a-f]{64}"},
               "replacement":{"type":"string","maxLength":1048576},
               "startLine":{"type":"integer","minimum":1},
               "endLine":{"type":"integer","minimum":1,"maximum":200000}}}
              """),
          JsonSchemas.parse("{\"type\":\"object\"}"),
          RiskLevel.WORKSPACE_WRITE,
          Idempotency.CONDITIONAL,
          Duration.ofSeconds(10),
          2 * 1024 * 1024,
          64 * 1024,
          Set.of());

  private final List<String> writableGlobs;
  private final List<String> directWritableGlobs;

  public ApplyPatchTool(List<String> writableGlobs) {
    this(writableGlobs, List.of("**"));
  }

  public ApplyPatchTool(List<String> writableGlobs, List<String> directWritableGlobs) {
    this.directWritableGlobs = List.copyOf(directWritableGlobs);
    this.writableGlobs = List.copyOf(writableGlobs);
    if (writableGlobs.isEmpty()) {
      throw new IllegalArgumentException("At least one writable glob is required");
    }
  }

  @Override
  public ToolDescriptor descriptor() {
    return DESCRIPTOR;
  }

  @Override
  public JsonNode execute(ToolContext context, JsonNode input) {
    var relative = input.path("path").asText();
    if (!allowed(
            relative, context.baselineRepository() == null ? writableGlobs : directWritableGlobs)
        || (context.baselineRepository() != null && protectedDirectPath(relative))) {
      throw new ToolFailureException(
          ToolErrorCode.PATH_VIOLATION, "Patch target is outside configured writable globs");
    }
    var path = WorkspacePaths.writable(context.workspaceRoot(), relative);
    try {
      var current = Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
      if (!PatchSupport.sha256(current).equals(input.path("expectedSha256").asText())) {
        throw new ToolFailureException(
            ToolErrorCode.PATCH_CONFLICT, "Patch context no longer matches the workspace file");
      }
      if (context.baselineRepository() != null) {
        var directory =
            context
                .baselineRepository()
                .resolve(".git")
                .resolve("legacypilot-backups")
                .resolve(context.runId());
        Files.createDirectories(directory);
        var digest = PatchSupport.sha256(relative + "\n" + current);
        var backup = directory.resolve(digest + ".json");
        var record =
            MAPPER
                .createObjectNode()
                .put("path", relative)
                .put("existed", Files.exists(path))
                .put("content", current)
                .put("sha256", PatchSupport.sha256(current));
        Files.writeString(backup, MAPPER.writeValueAsString(record), StandardCharsets.UTF_8);
      }
      var ranged = input.has("startLine") || input.has("endLine");
      if (ranged && (!input.has("startLine") || !input.has("endLine"))) {
        throw new ToolFailureException(
            ToolErrorCode.INVALID_INPUT_SCHEMA,
            "startLine and endLine must be provided together for a range patch");
      }
      var suppliedReplacement = input.path("replacement").asText();
      var replacement =
          ranged
              ? PatchSupport.replaceLines(
                  current,
                  input.path("startLine").asInt(),
                  input.path("endLine").asInt(),
                  suppliedReplacement)
              : suppliedReplacement;
      var parent = java.util.Objects.requireNonNull(path.getParent(), "patch parent");
      var temporary = Files.createTempFile(parent, ".legacypilot-patch-", ".tmp");
      try {
        Files.writeString(temporary, replacement, StandardCharsets.UTF_8);
        if (Files.exists(path) && Files.getFileStore(path).supportsFileAttributeView("posix")) {
          Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(path));
        }
        if (context.baselineRepository() != null) {
          var latest =
              Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
          if (!latest.equals(current)) {
            throw new ToolFailureException(
                ToolErrorCode.PATCH_CONFLICT,
                "File changed while preparing the patch; re-read it before retrying");
          }
        }
        Files.move(
            temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temporary);
      }
      var result = MAPPER.createObjectNode();
      result.put("path", relative);
      result.put("sha256", PatchSupport.sha256(replacement));
      result.put("bytesWritten", replacement.getBytes(StandardCharsets.UTF_8).length);
      return result;
    } catch (ToolFailureException exception) {
      throw exception;
    } catch (IOException exception) {
      throw new ToolFailureException(
          ToolErrorCode.COMMAND_FAILED, "Unable to apply patch", exception);
    }
  }

  private static boolean protectedDirectPath(String relative) {
    for (var part : java.nio.file.Path.of(relative)) {
      var name = part.toString();
      if (Set.of(
                  ".git",
                  ".legacy-pilot",
                  "node_modules",
                  "target",
                  "build",
                  "dist",
                  "vendor",
                  ".venv",
                  "venv",
                  "__pycache__",
                  ".gradle",
                  ".idea",
                  ".next")
              .contains(name)
          || name.equals(".env")
          || name.startsWith(".env.")
          || name.endsWith(".pem")
          || name.endsWith(".key")) {
        return true;
      }
    }
    return false;
  }

  private static boolean allowed(String relative, List<String> globs) {
    var path = java.nio.file.Path.of(relative).normalize();
    return globs.stream()
        .anyMatch(
            glob -> {
              if (glob.endsWith("/**")) {
                var prefix = java.nio.file.Path.of(glob.substring(0, glob.length() - 3));
                return path.startsWith(prefix) && !path.equals(prefix);
              }
              return FileSystems.getDefault().getPathMatcher("glob:" + glob).matches(path);
            });
  }
}
