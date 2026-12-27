package io.legacypilot.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConnectedProjectToolsTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private HttpServer server;
  private URI base;
  private ConnectedProjectTools tools;
  private final Map<String, String> bodies = new ConcurrentHashMap<>();
  private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
  private final List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
  private final AtomicInteger redirectedCalls = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::respond);
    server.start();
    base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
    tools = new ConnectedProjectTools(base, "project-one", "test-credential", MAPPER);
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void describesSevenReadOnlyToolsAndDualEvidenceInstructions() {
    assertEquals(7, tools.listTools().size());
    for (var tool : tools.listTools()) {
      assertTrue(tool.at("/annotations/readOnlyHint").asBoolean());
      assertFalse(tool.at("/inputSchema/additionalProperties").asBoolean());
      assertFalse(tool.at("/inputSchema/properties").has("projectId"));
    }
    assertTrue(tools.instructions().contains("BOTH library.search and project.search_source"));
    assertTrue(tools.instructions().contains("project-one"));
    assertTrue(calls.isEmpty());
  }

  @Test
  void callsFixedAuthenticatedGetEndpointsAndReturnsUsableTextForOlderClients() throws Exception {
    bodies.put(
        "/api/v1/projects/project-one/mcp/info",
        "{\"projectId\":\"project-one\",\"revision\":\"abc\"}");
    var result = tools.call("project.info", null);
    assertFalse(result.path("isError").asBoolean());
    assertEquals("abc", result.at("/structuredContent/revision").asText());
    assertEquals(
        result.path("structuredContent"), MAPPER.readTree(result.at("/content/0/text").asText()));
    assertEquals(List.of("GET /api/v1/projects/project-one/mcp/info"), calls);
  }

  @Test
  void preservesExactLibraryPositionsHashesAndExplicitHistoricVersion() throws Exception {
    bodies.put(
        "/api/v1/projects/project-one/library/search",
        """
        {"projectId":"project-one","status":"AVAILABLE","hits":[{"chunk":{
          "documentId":"doc-1","versionId":"old-v1","section":"PDF 第 2 页",
          "text":"退款7天","sha256":"frozen"}}]}
        """);
    var found = tools.call("library.search", json("{\"query\":\"退款 + & #/\",\"limit\":5}"));
    assertEquals("old-v1", found.at("/structuredContent/hits/0/chunk/versionId").asText());
    assertEquals("PDF 第 2 页", found.at("/structuredContent/hits/0/chunk/section").asText());
    assertTrue(calls.getFirst().contains("query=%E9%80%80%E6%AC%BE+%2B+%26+%23%2F"));
    bodies.put(
        "/api/v1/projects/project-one/library/documents/doc-1/versions/old-v1/text",
        "{\"projectId\":\"project-one\",\"versionId\":\"old-v1\",\"warnings\":[\"核对原件\"]}");
    var read =
        tools.call(
            "library.read_version",
            json(
                "{\"documentId\":\"doc-1\",\"versionId\":\"old-v1\",\"startLine\":2,\"endLine\":3,\"maxChars\":800}"));
    assertFalse(read.path("isError").asBoolean());
    assertEquals("核对原件", read.at("/structuredContent/warnings/0").asText());
    assertTrue(calls.getLast().contains("/versions/old-v1/text?"));
    assertFalse(calls.getLast().contains("documentId="));
  }

  @Test
  void filtersCatalogMetadataAndDisabledDocuments() throws Exception {
    bodies.put(
        "/api/v1/projects/project-one/library/catalog",
        """
        {"projectId":"project-one","status":"AVAILABLE","documents":[{
          "id":"doc-1","projectId":"project-one","title":"规范","enabled":true,
          "currentVersionId":"v-1","sourceRoot":"/private/secret","createdBy":"private-actor","tags":[]},
         {"id":"doc-2","projectId":"project-one","enabled":false,"currentVersionId":"v-2"},
         {"id":"doc-3","projectId":"project-one","enabled":true,"currentVersionId":"v-3","deleted":true},
         {"id":"doc-4","projectId":"project-one","enabled":true}]}
        """);
    var result = tools.call("library.list_documents", json("{}"));
    assertEquals(1, result.at("/structuredContent/documents").size());
    assertFalse(result.toString().contains("private"));
  }

  @Test
  void catalogHonorsProjectWideDisableWithoutListingDocuments() {
    bodies.put(
        "/api/v1/projects/project-one/library/catalog",
        "{\"projectId\":\"project-one\",\"status\":\"DISABLED\",\"documents\":[]}");
    var disabled = tools.call("library.list_documents", null);
    assertEquals("DISABLED", disabled.at("/structuredContent/status").asText());
    assertTrue(disabled.at("/structuredContent/documents").isEmpty());
    assertEquals(1, calls.size());
    bodies.put("/api/v1/projects/project-one/library/catalog", "{}");
    assertCode("INVALID_BACKEND_RESPONSE", tools.call("library.list_documents", null));
  }

  @Test
  void sourceAndVerificationRequestsRemainPinnedAndReadOnly() throws Exception {
    var revision = "a".repeat(40);
    var search =
        tools.call("project.search_source", json("{\"query\":\"daily limit\",\"limit\":3}"));
    assertFalse(search.path("isError").asBoolean());
    var source =
        tools.call(
            "project.read_source",
            json(
                "{\"revision\":\""
                    + revision
                    + "\",\"path\":\"src/A B.java\",\"startLine\":2,\"endLine\":5}"));
    assertFalse(source.path("isError").asBoolean());
    assertTrue(calls.getLast().contains("revision=" + revision));
    assertTrue(calls.getLast().contains("path=src%2FA+B.java"));
    assertFalse(
        tools
            .call("verification.get_report", json("{\"runId\":\"run-1\"}"))
            .path("isError")
            .asBoolean());
    assertTrue(calls.getLast().contains("/mcp/verification?runId=run-1"));
    assertTrue(calls.stream().allMatch(call -> call.startsWith("GET ")));
  }

  @Test
  void rejectsUnknownFieldsWrongTypesUnsafeIdentifiersAndInvalidRangesBeforeAnyNetwork()
      throws Exception {
    var bad =
        List.of(
            new String[] {"project.info", "{\"projectId\":\"other\"}"},
            new String[] {"project.info", "[]"},
            new String[] {"library.search", "{}"},
            new String[] {"library.search", "{\"query\":\" \"}"},
            new String[] {"library.search", "{\"query\":4}"},
            new String[] {"library.search", "{\"query\":\"x\",\"limit\":1.5}"},
            new String[] {"library.search", "{\"query\":\"x\",\"limit\":0}"},
            new String[] {"library.search", "{\"query\":\"x\",\"limit\":2147483648}"},
            new String[] {
              "library.read_version", "{\"documentId\":\"../bad\",\"versionId\":\"v1\"}"
            },
            new String[] {
              "library.read_version",
              "{\"documentId\":\"doc1\",\"versionId\":\"v1\",\"startLine\":10,\"endLine\":9}"
            },
            new String[] {
              "library.read_version",
              "{\"documentId\":\"doc1\",\"versionId\":\"v1\",\"endLine\":201}"
            },
            new String[] {"project.read_source", "{\"revision\":\"wrong\",\"path\":\"a.java\"}"},
            new String[] {
              "project.read_source",
              "{\"revision\":\"" + "a".repeat(40) + "\",\"path\":\"../a.java\"}"
            },
            new String[] {"verification.get_report", "{\"runId\":\"run?other=x\"}"});
    for (var row : bad) {
      assertCode("INVALID_ARGUMENT", tools.call(row[0], json(row[1])));
    }
    assertCode(
        "INVALID_ARGUMENT",
        tools.call("library.search", MAPPER.createObjectNode().put("query", "x".repeat(1001))));
    assertCode("UNREGISTERED_TOOL", tools.call("project.apply_patch", json("{}")));
    assertTrue(calls.isEmpty());
  }

  @Test
  void validatesConfiguredOriginsIdsAndCredentialWithoutEchoingSecrets() {
    for (var url :
        List.of(
            "http://example.com/api/v1",
            "http://127.0.0.1/api/v1?secret=x",
            "http://a:b@127.0.0.1/api/v1",
            "file:///api/v1",
            "https://example.com/other",
            "http://127.0.0.1:0/api/v1",
            "https://example.com/api/v1#secret")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new ConnectedProjectTools(URI.create(url), "p1", "secret", MAPPER));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new ConnectedProjectTools(base, "../other", "secret", MAPPER));
    for (String token : new String[] {null, "", "bad\r\nToken", "x".repeat(16385), "a b"}) {
      var exception =
          assertThrows(
              IllegalArgumentException.class,
              () -> new ConnectedProjectTools(base, "p1", token, MAPPER));
      assertFalse(exception.getMessage().contains("Token\n"));
    }
    assertNotNull(
        new ConnectedProjectTools(
            URI.create("https://example.com/api/v1/"), "project_1", "opaque-token", MAPPER));
  }

  @Test
  void mapsBackendErrorsWithoutLeakingBodiesAndDoesNotFollowRedirects() throws Exception {
    var path = "/api/v1/projects/project-one/mcp/info";
    var cases =
        Map.of(
            400,
            "INVALID_ARGUMENT",
            401,
            "AUTHENTICATION_REQUIRED",
            403,
            "ACCESS_DENIED",
            404,
            "NOT_FOUND",
            409,
            "CONFLICT",
            413,
            "RESPONSE_TOO_LARGE",
            429,
            "RATE_LIMITED",
            500,
            "BACKEND_UNAVAILABLE",
            302,
            "REDIRECT_REFUSED");
    for (var entry : cases.entrySet()) {
      statuses.put(path, entry.getKey());
      bodies.put(path, "secret-credential /private/path");
      var result = tools.call("project.info", json("{}"));
      assertCode(entry.getValue(), result);
      assertFalse(result.toString().contains("secret-credential"));
      assertFalse(result.toString().contains("/private"));
    }
    assertEquals(0, redirectedCalls.get());
  }

  @Test
  void rejectsMalformedOversizedAndWrongProjectResponsesThenRecovers() throws Exception {
    var path = "/api/v1/projects/project-one/mcp/info";
    for (var body : List.of("not-json", "null", "true", "{\"projectId\":\"other\"}", "[]")) {
      bodies.put(path, body);
      assertCode("INVALID_BACKEND_RESPONSE", tools.call("project.info", null));
    }
    bodies.put(path, "x".repeat(2 * 1024 * 1024 + 1));
    assertCode("RESPONSE_TOO_LARGE", tools.call("project.info", null));
    bodies.put(path, "{\"projectId\":\"project-one\"}");
    assertFalse(tools.call("project.info", null).path("isError").asBoolean());
    var catalog = "/api/v1/projects/project-one/library/catalog";
    for (var body :
        List.of(
            "{}",
            "{\"projectId\":\"other\",\"status\":\"AVAILABLE\",\"documents\":[]}",
            "{\"projectId\":\"project-one\",\"status\":\"AVAILABLE\",\"documents\":["
                + "{},".repeat(200)
                + "{}]}")) {
      bodies.put(catalog, body);
      assertCode("INVALID_BACKEND_RESPONSE", tools.call("library.list_documents", null));
    }
  }

  @Test
  void unavailableBackendHasStructuredFailure() {
    server.stop(0);
    assertCode("BACKEND_UNAVAILABLE", tools.call("project.info", null));
  }

  private void respond(HttpExchange exchange) throws IOException {
    try (exchange) {
      if (exchange.getRequestURI().getPath().equals("/redirect-target")) {
        redirectedCalls.incrementAndGet();
      }
      assertEquals(
          "Bearer test-credential", exchange.getRequestHeaders().getFirst("Authorization"));
      assertEquals("GET", exchange.getRequestMethod());
      assertEquals(0, exchange.getRequestBody().readAllBytes().length);
      calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
      var path = exchange.getRequestURI().getPath();
      var data =
          bodies
              .getOrDefault(path, "{\"projectId\":\"project-one\"}")
              .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Location", base.resolve("/redirect-target").toString());
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(statuses.getOrDefault(path, 200), data.length);
      exchange.getResponseBody().write(data);
    }
  }

  private static JsonNode json(String value) throws IOException {
    return MAPPER.readTree(value);
  }

  private static void assertCode(String expected, JsonNode result) {
    assertTrue(result.path("isError").asBoolean(), result.toString());
    assertEquals(expected, result.at("/structuredContent/errorCode").asText());
  }
}
