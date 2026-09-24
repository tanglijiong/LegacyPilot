package io.legacypilot.tool.git;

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
import io.legacypilot.workspace.GitRepositoryAccess;
import io.legacypilot.workspace.WorkspaceException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

public final class GitDiffTool implements AgentTool {

  private static final int MAX_OUTPUT = 1024 * 1024;
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final ToolDescriptor DESCRIPTOR =
      new ToolDescriptor(
          "git_diff",
          "Return the current workspace diff and change statistics without external diff drivers.",
          JsonSchemas.parse("{\"type\":\"object\",\"additionalProperties\":false}"),
          JsonSchemas.parse("{\"type\":\"object\"}"),
          RiskLevel.READ_ONLY,
          Idempotency.IDEMPOTENT,
          Duration.ofSeconds(10),
          1024,
          2 * MAX_OUTPUT,
          Set.of());

  @Override
  public ToolDescriptor descriptor() {
    return DESCRIPTOR;
  }

  @Override
  public JsonNode execute(ToolContext context, JsonNode input) {
    try {
      var snapshot = GitRepositoryAccess.diff(context.workspaceRoot(), MAX_OUTPUT);
      var untrackedStat = untrackedNumstat(context.workspaceRoot(), snapshot.untrackedPaths());
      var output = MAPPER.createObjectNode();
      output.put("diff", snapshot.patch());
      output.put("numstat", snapshot.numstat() + untrackedStat.text());
      output.put("status", snapshot.status());
      output.put("truncated", snapshot.truncated() || untrackedStat.truncated());
      return output;
    } catch (WorkspaceException exception) {
      throw new ToolFailureException(
          ToolErrorCode.COMMAND_FAILED, "Unable to inspect Git changes", exception);
    }
  }

  private static UntrackedStat untrackedNumstat(Path workspace, List<String> paths) {
    var text = new StringBuilder();
    var truncated = false;
    for (var relative : paths) {
      if (relative.isBlank()) {
        continue;
      }
      var file = workspace.resolve(relative).normalize();
      if (!file.startsWith(workspace.normalize()) || !Files.isRegularFile(file)) {
        continue;
      }
      try {
        if (Files.size(file) > MAX_OUTPUT) {
          truncated = true;
          continue;
        }
        text.append(countLines(file)).append("\t0\t").append(relative).append('\n');
      } catch (IOException exception) {
        truncated = true;
      }
    }
    return new UntrackedStat(text.toString(), truncated);
  }

  private static long countLines(Path file) throws IOException {
    long lines = 0;
    int last = -1;
    try (InputStream stream = Files.newInputStream(file)) {
      int value;
      while ((value = stream.read()) >= 0) {
        last = value;
        if (value == '\n') {
          lines++;
        }
      }
    }
    return last >= 0 && last != '\n' ? lines + 1 : lines;
  }

  private record UntrackedStat(String text, boolean truncated) {}
}
