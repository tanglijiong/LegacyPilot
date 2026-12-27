package io.legacypilot.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.model.ModelUsage;
import io.legacypilot.model.RawModelResponse;
import io.legacypilot.tool.spi.JsonSchemas;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConversationModelTest {

  @Test
  void retainsUsageAndDeadlineAcrossRecovery() {
    var calls = new AtomicInteger();
    var model =
        new ConversationModel(
            request -> {
              calls.incrementAndGet();
              return new RawModelResponse(
                  "{}", new ModelUsage(2, 3, BigDecimal.ZERO, "fixture"), Duration.ZERO);
            },
            new ObjectMapper(),
            "fixture",
            Duration.ofSeconds(120));
    var session = model.session("recover");
    session.resume(
        Map.of("modelCalls", "2", "tokens", "10", "durationMillis", "30", "transientRetries", "1"));
    session.generate("answer", "hello", JsonSchemas.parse("{\"type\":\"object\"}"), JsonNode.class);
    assertEquals("3", session.metrics().get("modelCalls"));
    assertEquals("15", session.metrics().get("tokens"));
    assertEquals("1", session.metrics().get("transientRetries"));
    assertEquals(1, calls.get());
    var expired = model.session("expired");
    expired.resume(Map.of("durationMillis", "120000"));
    assertThrows(IllegalStateException.class, expired::checkDeadline);
    assertThrows(
        IllegalArgumentException.class,
        () -> new ConversationModel(request -> null, new ObjectMapper(), "fixture", Duration.ZERO));
  }
}
