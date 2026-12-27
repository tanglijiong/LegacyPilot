package io.legacypilot.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.context.InputBudget;
import io.legacypilot.model.ModelException;
import io.legacypilot.model.ModelRequest;
import io.legacypilot.model.ModelUsage;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.model.StructuredModelGateway;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** A separate bounded gateway: task/demo format-correction settings never apply to chat. */
@Service
public final class ConversationModel {

  private final RawModelClient raw;

  private final ObjectMapper mapper;

  private final String model;

  private final Duration timeout;

  @Value("${legacy-pilot.execution.context-token-budget:12000}")
  private int contextTokenBudget = 12000;

  public ConversationModel(
      RawModelClient raw,
      ObjectMapper mapper,
      @Value("${legacy-pilot.execution.model:local-model}") String model,
      @Value("${legacy-pilot.conversation.maximum-duration:120s}") Duration timeout) {
    if (timeout.isNegative()
        || timeout.isZero()
        || timeout.compareTo(Duration.ofSeconds(120)) > 0) {
      throw new IllegalArgumentException("conversation duration must be in (0,120s]");
    }
    this.raw = raw;
    this.mapper = mapper;
    this.model = model;
    this.timeout = timeout;
  }

  public Session session(String turnId) {
    return new Session(turnId);
  }

  public final class Session {

    private final long started = System.nanoTime();

    private final String turnId;

    private int calls;
    private long priorDurationMillis;

    private int transientRetries;

    private ModelUsage usage = ModelUsage.NONE;

    Session(String turnId) {
      this.turnId = turnId;
    }

    public void resume(Map<String, String> metrics) {
      calls = Integer.parseInt(metrics.getOrDefault("modelCalls", "0"));
      transientRetries = Integer.parseInt(metrics.getOrDefault("transientRetries", "0"));
      priorDurationMillis = Long.parseLong(metrics.getOrDefault("durationMillis", "0"));
      usage =
          new ModelUsage(
              Integer.parseInt(metrics.getOrDefault("tokens", "0")),
              0,
              new java.math.BigDecimal(metrics.getOrDefault("costUsd", "0")),
              model);
    }

    public void checkDeadline() {
      if (System.nanoTime() - started + priorDurationMillis * 1_000_000 >= timeout.toNanos()) {
        throw new IllegalStateException("对话处理超时，请重试");
      }
    }

    public <T> T generate(String instructions, String prompt, JsonNode schema, Class<T> type) {
      InputBudget.require(contextTokenBudget, 1024, instructions, prompt, schema.toString());
      var gateway =
          new StructuredModelGateway(
              request -> {
                while (true) {
                  checkDeadline();
                  InputBudget.require(
                      contextTokenBudget,
                      1024,
                      request.systemPrompt(),
                      request.userPrompt(),
                      request.outputSchema().toString());
                  calls++;
                  var remaining =
                      timeout
                          .minusNanos(System.nanoTime() - started)
                          .minusMillis(priorDurationMillis);
                  try {
                    var response =
                        raw.complete(
                            new ModelRequest(
                                request.systemPrompt(),
                                request.userPrompt(),
                                request.outputSchema(),
                                request.model(),
                                request.temperature(),
                                remaining,
                                request.metadata()));
                    usage = usage.plus(response.usage());
                    checkDeadline();
                    return response;
                  } catch (ModelException exception) {
                    if (!exception.retryable() || transientRetries >= 1) {
                      throw exception;
                    }
                    transientRetries++;
                  }
                }
              },
              mapper,
              1);
      return gateway
          .generate(
              new ModelRequest(
                  instructions,
                  prompt,
                  schema,
                  model,
                  0.0,
                  timeout,
                  Map.of("turnId", turnId, "phase", "conversation")),
              type)
          .value();
    }

    public Map<String, String> metrics() {
      return Map.of(
          "modelCalls",
          Integer.toString(calls),
          "transientRetries",
          Integer.toString(transientRetries),
          "tokens",
          Integer.toString(usage.totalTokens()),
          "costUsd",
          usage.estimatedCostUsd().toPlainString(),
          "durationMillis",
          Long.toString(priorDurationMillis + (System.nanoTime() - started) / 1_000_000));
    }
  }
}
