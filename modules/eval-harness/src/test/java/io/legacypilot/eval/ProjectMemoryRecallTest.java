package io.legacypilot.eval;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.context.MemorySelector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProjectMemoryRecallTest {

  @Test
  void measuresAnnotatedRecallAndIrrelevantQueriesWithoutModelCalls() throws Exception {
    var mapper = new ObjectMapper();
    var input = getClass().getResourceAsStream("/memory/recall-cases.json");
    if (input == null) {
      throw new IllegalStateException("Missing memory eval fixture");
    }
    Dataset dataset;
    try (input) {
      dataset = mapper.readValue(input, Dataset.class);
    }
    var selector = new MemorySelector();
    var candidates = dataset.memories();
    int hits = 0;
    int selected = 0;
    var times = new ArrayList<Long>();
    var details = new ArrayList<Map<String, Object>>();
    for (int repeat = 0; repeat < 3; repeat++) {
      for (var item : dataset.cases()) {
        long started = System.nanoTime();
        var actual = selector.select(item.query(), candidates, 1200);
        long duration = (System.nanoTime() - started) / 1000;
        times.add(duration);
        boolean hit = actual.containsAll(item.expected());
        if (hit) {
          hits++;
        }
        selected += actual.size();
        details.add(
            Map.of(
                "id",
                item.id(),
                "repeat",
                repeat,
                "expected",
                item.expected(),
                "selected",
                actual,
                "hit",
                hit,
                "microseconds",
                duration));
      }
    }
    times.sort(Long::compare);
    var output = Path.of("target/memory-recall-evidence.json");
    Files.createDirectories(output.getParent());
    mapper
        .writerWithDefaultPrettyPrinter()
        .writeValue(
            output.toFile(),
            Map.of(
                "cases",
                dataset.cases().size(),
                "repeats",
                3,
                "hits",
                hits,
                "queries",
                details.size(),
                "recallAt8",
                (double) hits / details.size(),
                "precision",
                (double) hits / selected,
                "p95Microseconds",
                times.get((int) (times.size() * .95)),
                "details",
                details));
    assertTrue((double) hits / selected >= .8, "Memory precision below 80 percent");
    assertTrue(hits >= details.size() * .9, "See target/memory-recall-evidence.json");
    assertTrue(selector.select("天气如何，咖啡好喝吗", candidates, 1200).isEmpty());
    var large = new ArrayList<>(candidates);
    for (int i = 20; i < 500; i++) {
      large.add(new MemorySelector.Candidate("noise" + i, "无关记录" + i, "完全无关的材料" + i, false));
    }
    var measures = new ArrayList<Long>();
    for (int i = 0; i < 30; i++) {
      long start = System.nanoTime();
      selector.select("OrderService 每日限额", large, 1200);
      measures.add(System.nanoTime() - start);
    }
    measures.sort(Long::compare);
    assertTrue(measures.get(28) < 100_000_000, "500-item recall exceeded 100ms p95");
  }

  record Question(String id, String query, List<String> expected) {}

  record Dataset(
      String description, List<MemorySelector.Candidate> memories, List<Question> cases) {}
}
