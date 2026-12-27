package io.legacypilot.mcp;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Objects;

public final class McpStdioServer {
  public static final String PROTOCOL_VERSION = "2025-06-18";
  static final int MAX_REQUEST_CHARACTERS = 1024 * 1024;

  private final BufferedReader input;
  private final PrintWriter output;
  private final McpToolHandler tools;
  private final ObjectMapper mapper;
  private final String serverVersion;
  private boolean skipLineFeed;

  public McpStdioServer(
      BufferedReader input, PrintWriter output, McpToolHandler tools, ObjectMapper mapper) {
    this(input, output, tools, mapper, runtimeVersion());
  }

  McpStdioServer(
      BufferedReader input,
      PrintWriter output,
      McpToolHandler tools,
      ObjectMapper mapper,
      String serverVersion) {
    this.input = Objects.requireNonNull(input);
    this.output = Objects.requireNonNull(output);
    this.tools = Objects.requireNonNull(tools);
    this.mapper = Objects.requireNonNull(mapper);
    this.serverVersion = Objects.requireNonNull(serverVersion);
  }

  public void serve() throws IOException {
    InputFrame frame;
    while ((frame = readFrame()) != null) {
      if (frame.oversized()) {
        write(error(null, -32600, "Request exceeds input limit"));
      } else if (!frame.text().isBlank()) {
        handleLine(frame.text());
      }
    }
  }

  void handleLine(String line) {
    if (line.length() > MAX_REQUEST_CHARACTERS) {
      write(error(null, -32600, "Request exceeds input limit"));
      return;
    }
    JsonNode request;
    try (var parser = mapper.createParser(line)) {
      parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
      request = mapper.readTree(parser);
      if (parser.nextToken() != null) {
        write(error(null, -32700, "Parse error"));
        return;
      }
    } catch (IOException exception) {
      write(error(null, -32700, "Parse error"));
      return;
    }
    if (!validEnvelope(request)) {
      write(error(null, -32600, "Invalid Request"));
      return;
    }
    var id = request.get("id");
    // Notifications never invoke request-only tools and never receive a response.
    if (id == null) {
      return;
    }
    var method = request.path("method").asText();
    var params = request.path("params");
    if ((!params.isMissingNode() && !params.isObject())
        || (params.has("_meta") && !params.path("_meta").isObject())) {
      write(error(id, -32602, "Invalid params"));
      return;
    }
    JsonNode result;
    try {
      switch (method) {
        case "initialize" -> {
          if (!validInitializeParams(params)) {
            write(error(id, -32602, "Invalid params"));
            return;
          }
          result = initialize();
        }
        case "ping" -> result = mapper.createObjectNode();
        case "tools/list" -> {
          if (params.has("cursor") && !params.path("cursor").isTextual()) {
            write(error(id, -32602, "Invalid params"));
            return;
          }
          var listed = tools.listTools();
          if (listed == null || !listed.isArray()) {
            write(error(id, -32603, "Internal error"));
            return;
          }
          result = mapper.createObjectNode().set("tools", listed);
        }
        case "tools/call" -> {
          if (!nonblankText(params.path("name"))
              || (params.has("arguments") && !params.path("arguments").isObject())) {
            write(error(id, -32602, "Invalid params"));
            return;
          }
          result =
              tools.call(
                  params.path("name").asText(),
                  params.has("arguments") ? params.path("arguments") : mapper.createObjectNode());
        }
        default -> {
          write(error(id, -32601, "Method not found"));
          return;
        }
      }
      if (result == null || !result.isObject()) {
        write(error(id, -32603, "Internal error"));
        return;
      }
    } catch (RuntimeException exception) {
      write(error(id, -32603, "Internal error"));
      return;
    }
    var response = mapper.createObjectNode().put("jsonrpc", "2.0");
    response.set("id", id);
    response.set("result", result);
    write(response);
  }

  private boolean validEnvelope(JsonNode request) {
    return request != null
        && request.isObject()
        && request.path("jsonrpc").isTextual()
        && request.path("jsonrpc").asText().equals("2.0")
        && request.path("method").isTextual()
        && !request.has("result")
        && !request.has("error")
        && (!request.has("id")
            || request.path("id").isTextual()
            || request.path("id").isIntegralNumber());
  }

  private boolean validInitializeParams(JsonNode params) {
    if ((params.has("protocolVersion") && !nonblankText(params.path("protocolVersion")))
        || (params.has("capabilities") && !params.path("capabilities").isObject())) {
      return false;
    }
    if (!params.has("clientInfo")) {
      return true;
    }
    var client = params.path("clientInfo");
    return client.isObject()
        && nonblankText(client.path("name"))
        && nonblankText(client.path("version"))
        && (!client.has("title") || client.path("title").isTextual());
  }

  private boolean nonblankText(JsonNode value) {
    return value.isTextual() && !value.asText().isBlank();
  }

  private InputFrame readFrame() throws IOException {
    var text = new StringBuilder();
    var oversized = false;
    int character;
    while ((character = input.read()) != -1) {
      if (skipLineFeed) {
        skipLineFeed = false;
        if (character == '\n') {
          continue;
        }
      }
      if (character == '\n' || character == '\r') {
        skipLineFeed = character == '\r';
        return new InputFrame(text.toString(), oversized);
      }
      if (text.length() < MAX_REQUEST_CHARACTERS) {
        text.append((char) character);
      } else {
        oversized = true;
      }
    }
    return text.isEmpty() && !oversized ? null : new InputFrame(text.toString(), oversized);
  }

  private JsonNode initialize() {
    var result = mapper.createObjectNode();
    result.put("protocolVersion", PROTOCOL_VERSION);
    result.putObject("capabilities").putObject("tools").put("listChanged", false);
    result
        .putObject("serverInfo")
        .put("name", "legacy-pilot-java-project")
        .put("version", serverVersion);
    var instructions = tools.instructions();
    if (!instructions.isBlank()) {
      result.put("instructions", instructions);
    }
    return result;
  }

  private static String runtimeVersion() {
    var implementationVersion = McpStdioServer.class.getPackage().getImplementationVersion();
    return implementationVersion == null || implementationVersion.isBlank()
        ? "development"
        : implementationVersion;
  }

  private JsonNode error(JsonNode id, int code, String message) {
    var response = mapper.createObjectNode().put("jsonrpc", "2.0");
    response.set("id", id == null ? mapper.nullNode() : id);
    response.putObject("error").put("code", code).put("message", message);
    return response;
  }

  private void write(JsonNode value) {
    output.println(value);
    output.flush();
  }

  private record InputFrame(String text, boolean oversized) {}
}
