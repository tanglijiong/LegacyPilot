package io.legacypilot.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Fixed authenticated REST origin and project; callers cannot supply URLs, methods or credentials.
 */
final class McpProjectClient {
  private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
  private final URI base;
  private final String project;
  private final String token;
  private final ObjectMapper mapper;
  private final HttpClient client;
  private final Duration requestTimeout;

  McpProjectClient(URI base, String project, String token, ObjectMapper mapper) {
    this(base, project, token, mapper, Duration.ofSeconds(30));
  }

  McpProjectClient(
      URI base, String project, String token, ObjectMapper mapper, Duration requestTimeout) {
    if (requestTimeout == null
        || requestTimeout.toMillis() < 1
        || requestTimeout.compareTo(Duration.ofSeconds(30)) > 0) {
      throw new IllegalArgumentException("Request timeout must be between 1 ms and 30 seconds");
    }
    this.requestTimeout = requestTimeout;
    var host = base.getHost();
    var loopback = List.of("localhost", "127.0.0.1", "::1", "[::1]");
    if (host == null
        || !("https".equals(base.getScheme())
            || ("http".equals(base.getScheme()) && loopback.contains(host)))
        || base.getUserInfo() != null
        || base.getQuery() != null
        || base.getFragment() != null
        || !("/api/v1".equals(base.getRawPath()) || "/api/v1/".equals(base.getRawPath()))
        || base.getPort() == 0) {
      throw new IllegalArgumentException("Server must be HTTPS or loopback HTTP with /api/v1 path");
    }
    id(project);
    if (token == null
        || token.isBlank()
        || token.length() > 16384
        || token.chars().anyMatch(c -> c < 33 || c > 126)) {
      throw new IllegalArgumentException(
          "LEGACY_PILOT_MCP_TOKEN must contain a valid bearer credential");
    }
    this.base = URI.create(base.toASCIIString().replaceAll("/$", ""));
    this.project = project;
    this.token = token;
    this.mapper = mapper;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  String project() {
    return project;
  }

  static String id(String value) {
    if (value == null
        || !value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        || value.equals(".")
        || value.equals("..")) {
      throw new IllegalArgumentException("Invalid identifier");
    }
    return value;
  }

  JsonNode get(String suffix, Map<String, String> parameters) {
    var query =
        parameters.entrySet().stream()
            .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(Collectors.joining("&"));
    var uri =
        URI.create(base + "/projects/" + project + suffix + (query.isEmpty() ? "" : "?" + query));
    var request =
        HttpRequest.newBuilder(uri)
            .timeout(requestTimeout)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/json")
            .GET()
            .build();
    var future = client.sendAsync(request, ignored -> new LimitedBody());
    try {
      var response = future.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
      var status = response.statusCode();
      if (status < 200 || status >= 300) {
        throw new BackendFailure(
            switch (status) {
              case 400 -> "INVALID_ARGUMENT";
              case 401 -> "AUTHENTICATION_REQUIRED";
              case 403 -> "ACCESS_DENIED";
              case 404 -> "NOT_FOUND";
              case 409 -> "CONFLICT";
              case 413 -> "RESPONSE_TOO_LARGE";
              case 429 -> "RATE_LIMITED";
              default -> status >= 300 && status < 400 ? "REDIRECT_REFUSED" : "BACKEND_UNAVAILABLE";
            });
      }
      var value = mapper.readTree(response.body());
      if (value == null || (!value.isObject() && !value.isArray())) {
        throw new BackendFailure("INVALID_BACKEND_RESPONSE");
      }
      return value;
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new BackendFailure("BACKEND_TIMEOUT");
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new BackendFailure("CANCELLED");
    } catch (ExecutionException e) {
      throw new BackendFailure(
          e.getCause() instanceof BodyLimit
              ? "RESPONSE_TOO_LARGE"
              : e.getCause() instanceof HttpTimeoutException
                  ? "BACKEND_TIMEOUT"
                  : "BACKEND_UNAVAILABLE");
    } catch (IOException e) {
      throw new BackendFailure("INVALID_BACKEND_RESPONSE");
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  static final class BackendFailure extends RuntimeException {
    BackendFailure(String code) {
      super(code);
    }
  }

  private static final class BodyLimit extends IOException {}

  private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private Flow.Subscription subscription;

    @Override
    public CompletionStage<byte[]> getBody() {
      return result.minimalCompletionStage();
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
      subscription = value;
      value.request(1);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      var current = Objects.requireNonNull(subscription);
      for (var buffer : buffers) {
        if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
          current.cancel();
          result.completeExceptionally(new BodyLimit());
          return;
        }
        var part = new byte[buffer.remaining()];
        buffer.get(part);
        bytes.writeBytes(part);
      }
      current.request(1);
    }

    @Override
    public void onError(Throwable error) {
      result.completeExceptionally(error);
    }

    @Override
    public void onComplete() {
      result.complete(bytes.toByteArray());
    }
  }
}
