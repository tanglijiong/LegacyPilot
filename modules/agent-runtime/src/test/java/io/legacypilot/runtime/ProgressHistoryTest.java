package io.legacypilot.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.legacypilot.model.ModelUsage;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProgressHistoryTest {

  @TempDir Path directory;

  @Test
  void detectsIdenticalResultsAndAlternatingCyclesButAllowsNewPages() {
    assertTrue(ProgressHistory.stalled(List.of("A", "A")));
    assertTrue(ProgressHistory.stalled(List.of("A", "B", "A", "B")));
    assertFalse(ProgressHistory.stalled(List.of("page-1", "page-2", "page-3", "page-4")));
    assertFalse(ProgressHistory.stalled(List.of("old-source", "new-source")));
    assertEquals(
        List.of("B", "C", "D", "E"), ProgressHistory.append(List.of("A", "B", "C", "D"), "E"));
  }

  @Test
  void persistsProgressAndReadsOldCheckpointsWithEmptyHistory() throws Exception {
    var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    var checkpoint =
        new AgentCheckpoint(
            "progress-test",
            RuntimeStatus.EXECUTING,
            null,
            1,
            0,
            ModelUsage.NONE,
            Instant.EPOCH,
            Instant.EPOCH,
            null,
            "",
            0,
            "",
            List.of("A"));
    var store = new FileCheckpointStore(directory, mapper);
    store.save(checkpoint);
    assertEquals(
        List.of("A"),
        new FileCheckpointStore(directory, mapper)
            .load("progress-test")
            .orElseThrow()
            .progressHistory());
    var tree = mapper.valueToTree(checkpoint);
    ((com.fasterxml.jackson.databind.node.ObjectNode) tree).remove("progressHistory");
    assertEquals(List.of(), mapper.treeToValue(tree, AgentCheckpoint.class).progressHistory());
  }
}
