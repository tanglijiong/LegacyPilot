package io.legacypilot.mcp;

import com.fasterxml.jackson.databind.JsonNode;

public interface McpToolHandler {
  JsonNode listTools();

  JsonNode call(String externalName, JsonNode arguments);

  default String instructions() {
    return "";
  }
}
