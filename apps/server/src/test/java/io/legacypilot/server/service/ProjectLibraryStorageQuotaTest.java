package io.legacypilot.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Real retained raw files near 500 MiB; this tests admission, not valid-text parsing throughput.
 */
class ProjectLibraryStorageQuotaTest {
  @TempDir Path temporary;

  @Test
  void accountsRetainedOriginalsAndSerializesCompetingAdmissionsAtFiveHundredMiB()
      throws Exception {
    try (var source = new HikariDataSource()) {
      source.setJdbcUrl("jdbc:h2:file:" + temporary.resolve("quota-db") + ";MODE=PostgreSQL");
      Flyway.configure().dataSource(source).load().migrate();
      var jdbc = JdbcClient.create(source);
      jdbc.sql(
              "INSERT INTO projects (id,source,repository_path,base_revision,registered_at)"
                  + " VALUES ('quota','synthetic','fixture','abc',:now)")
          .param("now", Timestamp.from(Instant.now()))
          .update();
      var storage = temporary.resolve("storage");
      var mapper = new ObjectMapper().findAndRegisterModules();
      var library = new ProjectLibraryService(jdbc, mapper, source, Clock.systemUTC(), storage);
      long start = System.nanoTime();
      try {
        var first =
            library.upload(
                "quota",
                null,
                "ready.txt",
                "转账要求权限。".getBytes(StandardCharsets.UTF_8),
                null,
                null,
                null,
                null,
                "acceptance",
                "ready");
        library.process("quota", first.job().id());
        assertEquals("READY", library.job("quota", first.job().id()).status());
        var bytes = new byte[8 * 1024 * 1024];
        java.util.Arrays.fill(bytes, (byte) 'x');
        // Originals count immediately, even before decoding; invalid or queued inputs cannot evade
        // quota.
        for (int i = 0; i < 61; i++) {
          bytes[0] = (byte) i;
          var current = library.get("quota", first.document().id());
          library.upload(
              "quota",
              current.id(),
              "retained.txt",
              bytes,
              null,
              current.version(),
              null,
              null,
              "acceptance",
              "retained-" + i);
        }
        var outcomes = new ArrayList<String>();
        try (var executor = Executors.newFixedThreadPool(2)) {
          var futures = new ArrayList<java.util.concurrent.Future<String>>();
          for (int i = 0; i < 2; i++) {
            int index = i;
            futures.add(
                executor.submit(
                    () -> {
                      var candidate = bytes.clone();
                      candidate[0] = (byte) (100 + index);
                      try {
                        library.upload(
                            "quota",
                            null,
                            "competing-" + index + ".txt",
                            candidate,
                            null,
                            null,
                            null,
                            null,
                            "acceptance",
                            "competing-" + index);
                        return "ACCEPTED";
                      } catch (IllegalArgumentException failure) {
                        return failure.getMessage();
                      }
                    }));
          }
          for (var future : futures) {
            outcomes.add(future.get(30, TimeUnit.SECONDS));
          }
        }
        assertEquals(1, outcomes.stream().filter(value -> value.equals("ACCEPTED")).count());
        assertEquals(1, outcomes.stream().filter(value -> value.contains("500 MiB")).count());
        var used = library.settings("quota").storedBytes();
        assertTrue(used >= 496L * 1024 * 1024 && used <= 500L * 1024 * 1024);
        assertEquals(
            first.version().id(), library.get("quota", first.document().id()).currentVersionId());
        long raw;
        try (var files = Files.walk(storage)) {
          raw =
              files
                  .filter(Files::isRegularFile)
                  .filter(path -> path.toString().endsWith(".original"))
                  .mapToLong(
                      path -> {
                        try {
                          return Files.size(path);
                        } catch (java.io.IOException e) {
                          throw new java.io.UncheckedIOException(e);
                        }
                      })
                  .sum();
        }
        // Files and immutable DB metadata agree; a rejected upload leaves no unaccounted original.
        long originalBytes =
            jdbc.sql("SELECT SUM(original_bytes) FROM library_versions WHERE project_id='quota'")
                .query(Long.class)
                .single();
        assertTrue(originalBytes >= 496L * 1024 * 1024);
        assertEquals(originalBytes, raw);
        var report =
            java.util.Map.of(
                "scope",
                "Real raw-file admission and retained-version quota; payloads intentionally left queued",
                "storedBytes",
                used,
                "acceptedOriginalBytes",
                originalBytes,
                "rawFileBytes",
                raw,
                "limitBytes",
                500L * 1024 * 1024,
                "outcomes",
                List.copyOf(outcomes),
                "oldReadyVersionRetained",
                true,
                "elapsedMillis",
                (System.nanoTime() - start) / 1_000_000.0);
        mapper
            .writerWithDefaultPrettyPrinter()
            .writeValue(Path.of("target/project-library-storage-quota.json").toFile(), report);
      } finally {
        library.stop();
      }
    }
  }
}
