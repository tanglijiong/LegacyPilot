package io.legacypilot.tool.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.tool.spi.ToolContext;
import io.legacypilot.tool.spi.ToolErrorCode;
import io.legacypilot.tool.spi.ToolFailureException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitDiffToolTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  @TempDir Path workspace;

  @Test
  void returnsDiffStatisticsAndDrainsOversizedOutput() throws Exception {
    git("init");
    git("config", "user.email", "test@example.invalid");
    git("config", "user.name", "Test");
    var file = workspace.resolve("example.txt");
    Files.writeString(file, "before\n");
    git("add", "example.txt");
    git("commit", "-m", "initial");
    Files.writeString(workspace.resolve(".legacypilot-workspace"), "run\n");
    var context = new ToolContext("run", workspace, Set.of(), false);
    var tool = new GitDiffTool();
    assertTrue(tool.execute(context, MAPPER.createObjectNode()).path("status").asText().isBlank());

    Files.writeString(file, "after\n");
    var output = tool.execute(context, MAPPER.createObjectNode());
    assertTrue(output.path("diff").asText().contains("+after"));
    assertTrue(output.path("numstat").asText().contains("example.txt"));
    assertTrue(output.path("status").asText().contains("example.txt"));

    Files.writeString(workspace.resolve("untracked.txt"), "new\n");
    var untrackedOutput = tool.execute(context, MAPPER.createObjectNode());
    assertTrue(untrackedOutput.path("status").asText().contains("untracked.txt"));
    assertTrue(untrackedOutput.path("numstat").asText().contains("1\t0\tuntracked.txt"));

    Files.writeString(file, "changed-line-that-is-long\n".repeat(60_000));
    assertTrue(tool.execute(context, MAPPER.createObjectNode()).path("truncated").asBoolean());
    assertEquals("git_diff", tool.descriptor().name());
  }

  @Test
  void reportsACommandFailureOutsideGitRepository() {
    var failure =
        assertThrows(
            ToolFailureException.class,
            () ->
                new GitDiffTool()
                    .execute(
                        new ToolContext("run", workspace, Set.of(), false),
                        MAPPER.createObjectNode()));
    assertEquals(ToolErrorCode.COMMAND_FAILED, failure.code());
  }

  @Test
  void directDiffUsesCurrentFileBaselineWithoutTouchingOriginalGitIndex(@TempDir Path shadow)
      throws Exception {
    git("init");
    git("config", "user.email", "test@example.invalid");
    git("config", "user.name", "Test");
    Files.writeString(workspace.resolve("example.txt"), "committed\n");
    git("add", ".");
    git("commit", "-m", "initial");
    Files.writeString(workspace.resolve("example.txt"), "local edits\n");
    var originalIndex = Files.readAllBytes(workspace.resolve(".git/index"));
    Files.writeString(shadow.resolve("example.txt"), "local edits\n");
    gitAt(shadow, "init");
    gitAt(shadow, "config", "user.email", "test@example.invalid");
    gitAt(shadow, "config", "user.name", "Test");
    gitAt(shadow, "add", ".");
    gitAt(shadow, "commit", "-m", "baseline");
    Files.writeString(workspace.resolve("example.txt"), "agent edit\n");
    Files.writeString(
        Files.createDirectories(workspace.resolve("node_modules")).resolve("ignored.js"),
        "artifact\n");
    var context = new ToolContext("direct", workspace, Set.of(), false, shadow);
    var output = new GitDiffTool().execute(context, MAPPER.createObjectNode());
    assertTrue(output.path("diff").asText().contains("+agent edit"));
    assertTrue(output.path("diff").asText().contains("-local edits"));
    assertTrue(!output.path("diff").asText().contains("-committed"));
    assertTrue(!output.path("numstat").asText().contains("node_modules"));
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        originalIndex, Files.readAllBytes(workspace.resolve(".git/index")));
  }

  private void git(String... arguments) throws Exception {
    gitAt(workspace, arguments);
  }

  private void gitAt(Path directory, String... arguments) throws Exception {
    var command = new java.util.ArrayList<String>();
    command.add("git");
    command.addAll(java.util.List.of(arguments));
    var process =
        new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
    assertEquals(0, process.waitFor(), new String(process.getInputStream().readAllBytes()));
  }
}
