package io.legacypilot.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class McpProjectClientDeadlineTest {
  @Test
  void boundsDelayedHeadersAndBodyAndPreservesInterrupt() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(executor);
      server.createContext(
          "/",
          exchange -> {
            try (exchange) {
              if (exchange.getRequestURI().getPath().endsWith("/body")) {
                exchange.sendResponseHeaders(200, 100);
              }
              try {
                Thread.sleep(200);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          });
      server.start();
      var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
      var client =
          new McpProjectClient(uri, "p1", "credential", new ObjectMapper(), Duration.ofMillis(80));
      for (var suffix : new String[] {"/headers", "/body"}) {
        long started = System.nanoTime();
        var failure =
            assertThrows(McpProjectClient.BackendFailure.class, () -> client.get(suffix, Map.of()));
        assertEquals("BACKEND_TIMEOUT", failure.getMessage());
        assertTrue(System.nanoTime() - started < Duration.ofSeconds(2).toNanos());
      }
      try {
        Thread.currentThread().interrupt();
        assertEquals(
            "CANCELLED",
            assertThrows(McpProjectClient.BackendFailure.class, () -> client.get("/body", Map.of()))
                .getMessage());
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
      assertThrows(
          IllegalArgumentException.class,
          () -> new McpProjectClient(uri, "p1", "credential", new ObjectMapper(), Duration.ZERO));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new McpProjectClient(
                  uri, "p1", "credential", new ObjectMapper(), Duration.ofSeconds(31)));
    } finally {
      server.stop(0);
    }
  }
}
