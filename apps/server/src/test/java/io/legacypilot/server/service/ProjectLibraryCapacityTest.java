package io.legacypilot.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.ImportResult;
import io.legacypilot.domain.library.ProjectLibrary.Selection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Real imports and persisted snapshots at the declared maximum; excludes model/source latency. */
class ProjectLibraryCapacityTest {
  @TempDir Path temporary;

  @Test
  void acceptsTwoHundredDocumentsTenThousandChunksAndMeasuresColdWarmRebuildAndImportLoad()
      throws Exception {
    var mapper = new ObjectMapper().findAndRegisterModules();
    try (var source = new HikariDataSource()) {
      source.setJdbcUrl(
          "jdbc:h2:file:"
              + temporary.resolve("capacity-db")
              + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0");
      source.setMaximumPoolSize(4);
      Flyway.configure().dataSource(source).load().migrate();
      var jdbc = JdbcClient.create(source);
      for (var project : List.of("capacity", "parallel-import")) {
        jdbc.sql(
                "INSERT INTO projects (id,source,repository_path,base_revision,registered_at)"
                    + " VALUES (:id,'capacity-fixture','fixture','abc',:now)")
            .param("id", project)
            .param("now", Timestamp.from(Instant.now()))
            .update();
      }
      long preparation = System.nanoTime();
      var initial = library(jdbc, mapper, source);
      var imports = new ArrayList<ImportResult>();
      try {
        for (int index = 0; index < 200; index++) {
          imports.add(upload(initial, "capacity", null, index, 50, "seed"));
        }
        try (var executor = Executors.newFixedThreadPool(2)) {
          var futures =
              imports.stream()
                  .map(
                      value -> executor.submit(() -> initial.process("capacity", value.job().id())))
                  .toList();
          for (var future : futures) {
            future.get(5, TimeUnit.MINUTES);
          }
        }
        assertEquals(200, initial.settings("capacity").documentCount());
        assertEquals(200, initial.list("capacity", null, "READY").size());
        assertEquals(10000, chunks(jdbc));
        assertThrows(
            IllegalArgumentException.class,
            () -> upload(initial, "capacity", null, 200, 50, "over-documents"));
        var overflow =
            upload(initial, "capacity", imports.getFirst().document().id(), 0, 51, "over-chunks");
        initial.process("capacity", overflow.job().id());
        assertEquals("FAILED", initial.job("capacity", overflow.job().id()).status());
        assertEquals(
            imports.getFirst().version().id(),
            initial.get("capacity", imports.getFirst().document().id()).currentVersionId());
        assertEquals(10000, chunks(jdbc));
      } finally {
        initial.stop();
      }
      double preparationMillis = millis(preparation);
      var library = library(jdbc, mapper, source);
      var cold = measure(library, "cold", 1);
      // No persistent search index exists: restart rebuilds from the same saved current versions.
      var warmup = measure(library, "warmup", 10);
      var warm = measure(library, "warm", 50);
      library.stop();
      library = library(jdbc, mapper, source);
      var rebuild = measure(library, "rebuild", 1);
      var active = library;
      var auxiliary = upload(active, "parallel-import", null, 201, 50, "auxiliary");
      active.process("parallel-import", auxiliary.job().id());
      var started = new CountDownLatch(2);
      List<Double> loaded;
      try (var executor = Executors.newFixedThreadPool(2)) {
        var first =
            executor.submit(
                () ->
                    importLoad(active, "capacity", imports.getFirst().document().id(), 0, started));
        var second =
            executor.submit(
                () ->
                    importLoad(active, "parallel-import", auxiliary.document().id(), 201, started));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        loaded = measure(active, "two-imports", 30);
        first.get(3, TimeUnit.MINUTES);
        second.get(3, TimeUnit.MINUTES);
      } finally {
        active.stop();
      }
      assertEquals(10000, chunks(jdbc));
      var report = new java.util.LinkedHashMap<String, Object>();
      report.put("generatedAt", Instant.now());
      report.put("dataset", "capacity-200-documents-50-sections-v1");
      report.put("documents", 200);
      report.put("currentChunks", 10000);
      report.put(
          "dataPreparation",
          "All 200 files uploaded and parsed by the real child JVM; no directly seeded document/version/chunk rows");
      report.put(
          "database",
          "H2 file, pooled JDBC, WRITE_DELAY=0; real persistence and project transaction locks");
      report.put(
          "measurement",
          "Library.recall including project/version filtering, BM25, budget packing, snapshot commit "
              + "and storage quota check; excludes source/model latency");
      report.put(
          "hardware",
          Map.of(
              "os",
              System.getProperty("os.name"),
              "arch",
              System.getProperty("os.arch"),
              "processors",
              Runtime.getRuntime().availableProcessors(),
              "jvmMaxHeap",
              Runtime.getRuntime().maxMemory()));
      report.put("preparationMillis", preparationMillis);
      report.put("cold", stats(cold));
      report.put("warmup", stats(warmup));
      report.put("warm", stats(warm));
      report.put("restartRebuild", stats(rebuild));
      report.put("twoConcurrentImports", stats(loaded));
      report.put(
          "quotaChecks",
          List.of(
              "201st document rejected",
              "10001st current chunk rejected without replacing ready version"));
      report.put("targetWarmP95Millis", 300);
      report.put("passed", p95(warm) <= 300);
      var path = Path.of("target/project-library-capacity.json");
      mapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), report);
      assertTrue(
          p95(warm) <= 300, "Capacity warm p95 exceeds 300ms; inspect " + path.toAbsolutePath());
    }
  }

  private ProjectLibraryService library(
      JdbcClient jdbc, ObjectMapper mapper, HikariDataSource source) {
    return new ProjectLibraryService(
        jdbc, mapper, source, Clock.systemUTC(), temporary.resolve("storage"));
  }

  private static ImportResult upload(
      ProjectLibraryService library,
      String project,
      String document,
      int index,
      int sections,
      String revision) {
    var text = new StringBuilder();
    for (int section = 0; section < sections; section++) {
      text.append("# CAP")
          .append(index)
          .append('_')
          .append(section)
          .append(" 结算规则\n")
          .append("业务标识 CAP")
          .append(index)
          .append('_')
          .append(section)
          .append(" 的转账限额为")
          .append(100000 + index * 100 + section)
          .append("元，按付款账户和自然日累计。")
          .append("异常时返回 HTTP 422 与 LIMIT_EXCEEDED，禁止自动调整阈值。来源标记 ")
          .append(index)
          .append('-')
          .append(revision)
          .append("。\n\n");
    }
    var current = document == null ? null : library.get(project, document);
    return library.upload(
        project,
        document,
        "capacity-" + index + ".md",
        text.toString().getBytes(StandardCharsets.UTF_8),
        "容量资料 " + index,
        current == null ? null : current.version(),
        null,
        null,
        "capacity-acceptance",
        project + "-" + index + "-" + revision);
  }

  private static void importLoad(
      ProjectLibraryService library,
      String project,
      String document,
      int index,
      CountDownLatch started) {
    started.countDown();
    for (int revision = 0; revision < 8; revision++) {
      var imported = upload(library, project, document, index, 50, "concurrent-" + revision);
      library.process(project, imported.job().id());
      assertEquals("READY", library.job(project, imported.job().id()).status());
    }
  }

  private static List<Double> measure(ProjectLibraryService library, String stage, int count) {
    var timings = new ArrayList<Double>();
    for (int i = 0; i < count; i++) {
      int index = 50 + (i * 17 % 150);
      int section = i * 7 % 50;
      var identifier = "CAP" + index + "_" + section;
      long start = System.nanoTime();
      var snapshot =
          library.recall(
              "capacity",
              "TURN",
              "capacity-" + stage + "-" + i,
              identifier + " 的转账限额是多少",
              Selection.auto(),
              2000);
      timings.add(millis(start));
      ProjectLibrary.validateSnapshot(snapshot);
      assertEquals(200, snapshot.versions().size());
      assertTrue(
          snapshot.chunks().stream().anyMatch(chunk -> chunk.text().contains(identifier + " 的")),
          identifier);
      assertTrue(snapshot.tokens() <= 2000);
    }
    return timings;
  }

  private static long chunks(JdbcClient jdbc) {
    return jdbc.sql(
            "SELECT COUNT(*) FROM library_chunks c JOIN library_documents d"
                + " ON d.current_version_id=c.version_id WHERE d.project_id='capacity' AND d.deleted=FALSE")
        .query(Long.class)
        .single();
  }

  private static double millis(long start) {
    return (System.nanoTime() - start) / 1_000_000.0;
  }

  private static double p95(List<Double> values) {
    return values.stream().sorted().toList().get((int) Math.ceil(values.size() * .95) - 1);
  }

  private static Map<String, Object> stats(List<Double> values) {
    return Map.of(
        "samples",
        values.size(),
        "p95Millis",
        p95(values),
        "minMillis",
        values.stream().mapToDouble(Double::doubleValue).min().orElseThrow(),
        "maxMillis",
        values.stream().mapToDouble(Double::doubleValue).max().orElseThrow(),
        "timingsMillis",
        values);
  }
}
