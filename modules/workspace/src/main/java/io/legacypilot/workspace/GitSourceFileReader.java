package io.legacypilot.workspace;

import io.legacypilot.application.error.SourceAccessException;
import io.legacypilot.application.port.SourceFileReader;
import io.legacypilot.domain.project.Project;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Reads bounded UTF-8 blobs directly from an immutable Git tree. */
public final class GitSourceFileReader implements SourceFileReader {

  private static final int MAX_CONTEXT_LINES = 100;
  private static final int MAX_RETURNED_LINES = 2_000;
  private final long maxFileBytes;

  public GitSourceFileReader(long maxFileBytes, Duration timeout) {
    if (maxFileBytes < 1
        || maxFileBytes > Integer.MAX_VALUE
        || timeout == null
        || timeout.isZero()
        || timeout.isNegative()) {
      throw new IllegalArgumentException("Source limits and timeout must be positive");
    }
    this.maxFileBytes = maxFileBytes;
  }

  @Override
  public SourceSnippet read(Project project, SourceReadRequest request) {
    if (!project.baseRevision().value().equalsIgnoreCase(request.revision())) {
      throw rejected(
          SourceAccessException.Reason.REVISION_MISMATCH,
          "Requested revision does not match the registered project revision");
    }
    var path = validatePath(request.path());
    validateRange(request);
    var repository = validateRepositoryRoot(project.repositoryPath());
    var blob =
        GitRepositoryAccess.readBlob(
            repository, request.revision(), path, Math.toIntExact(maxFileBytes));
    if (!blob.found()) {
      throw rejected(SourceAccessException.Reason.FILE_NOT_FOUND, "Source file was not found");
    }
    if (blob.symbolicLink()) {
      throw rejected(
          SourceAccessException.Reason.SYMBOLIC_LINK,
          "Symbolic-link source files are not readable");
    }
    if (blob.tooLarge()) {
      throw rejected(
          SourceAccessException.Reason.FILE_TOO_LARGE,
          "Source file exceeds the configured size limit");
    }
    var bytes = blob.bytes();
    var content = decodeText(bytes);
    var lines = splitLines(content);
    if (!request.fullFile() && request.endLine() > lines.size()) {
      throw rejected(
          SourceAccessException.Reason.INVALID_PATH, "Source line range exceeds the file");
    }
    var range = selectRange(request, lines.size());
    var snippet = String.join("\n", lines.subList(range.start() - 1, range.end()));
    var requested =
        request.fullFile()
            ? snippet
            : String.join("\n", lines.subList(request.startLine() - 1, request.endLine()));
    return new SourceSnippet(
        project.id().value(),
        project.baseRevision().value(),
        path,
        range.start(),
        range.end(),
        lines.size(),
        snippet,
        sha256(bytes),
        sha256(requested.getBytes(StandardCharsets.UTF_8)),
        sha256(snippet.getBytes(StandardCharsets.UTF_8)),
        range.start() > 1 || range.end() < lines.size());
  }

  private static String validatePath(String value) {
    if (value == null || value.isBlank() || value.length() > 4096 || value.indexOf('\0') >= 0) {
      throw rejected(SourceAccessException.Reason.INVALID_PATH, "Source path is invalid");
    }
    if (value.indexOf('\\') >= 0 || value.chars().anyMatch(Character::isISOControl)) {
      throw rejected(SourceAccessException.Reason.INVALID_PATH, "Source path is invalid");
    }
    var candidate = Path.of(value);
    if (candidate.isAbsolute() || candidate.getNameCount() == 0 || containsTraversal(candidate)) {
      throw rejected(
          SourceAccessException.Reason.INVALID_PATH,
          "Source path must be a repository-relative path without traversal");
    }
    var normalized = candidate.normalize().toString().replace(java.io.File.separatorChar, '/');
    if (normalized.equals(".") || normalized.startsWith("../")) {
      throw rejected(SourceAccessException.Reason.INVALID_PATH, "Source path escapes its root");
    }
    return normalized;
  }

  private static boolean containsTraversal(Path candidate) {
    for (var part : candidate) {
      if (part.toString().equals("..")) {
        return true;
      }
    }
    return false;
  }

  private static void validateRange(SourceReadRequest request) {
    if (request.contextLines() < 0 || request.contextLines() > MAX_CONTEXT_LINES) {
      throw rejected(
          SourceAccessException.Reason.RANGE_TOO_LARGE,
          "Source context must be between 0 and " + MAX_CONTEXT_LINES + " lines");
    }
    if (!request.fullFile()
        && (request.startLine() < 1 || request.endLine() < request.startLine())) {
      throw rejected(SourceAccessException.Reason.INVALID_PATH, "Source line range is invalid");
    }
  }

  private static Path validateRepositoryRoot(String value) {
    try {
      var configured = Path.of(value).toAbsolutePath().normalize();
      if (Files.isSymbolicLink(configured)) {
        throw rejected(
            SourceAccessException.Reason.INVALID_PATH,
            "Registered repository root must not be a symbolic link");
      }
      var real = configured.toRealPath();
      if (!Files.isDirectory(real)) {
        throw rejected(
            SourceAccessException.Reason.INVALID_PATH, "Registered repository root is unavailable");
      }
      return real;
    } catch (IOException | RuntimeException exception) {
      if (exception instanceof SourceAccessException sourceAccessException) {
        throw sourceAccessException;
      }
      throw new SourceAccessException(
          SourceAccessException.Reason.READ_FAILED,
          "Registered repository root is unavailable",
          exception);
    }
  }

  private static String decodeText(byte[] bytes) {
    for (var value : bytes) {
      if (value == 0) {
        throw rejected(
            SourceAccessException.Reason.BINARY_FILE, "Binary source files are not readable");
      }
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (java.nio.charset.CharacterCodingException exception) {
      throw new SourceAccessException(
          SourceAccessException.Reason.BINARY_FILE,
          "Source file is not valid UTF-8 text",
          exception);
    }
  }

  private static List<String> splitLines(String content) {
    var lines = new ArrayList<>(List.of(content.split("\\R", -1)));
    if (lines.size() > 1 && lines.getLast().isEmpty()) {
      lines.removeLast();
    }
    return lines.isEmpty() ? List.of("") : List.copyOf(lines);
  }

  private static Range selectRange(SourceReadRequest request, int totalLines) {
    if (request.fullFile()) {
      if (totalLines > MAX_RETURNED_LINES) {
        throw rejected(
            SourceAccessException.Reason.RANGE_TOO_LARGE,
            "Source file exceeds the full-view line limit");
      }
      return new Range(1, totalLines);
    }
    if (request.startLine() > totalLines) {
      throw rejected(
          SourceAccessException.Reason.INVALID_PATH, "Source line range exceeds the file");
    }
    var start = Math.max(1, request.startLine() - request.contextLines());
    var end = Math.min(totalLines, request.endLine() + request.contextLines());
    if (end - start + 1 > MAX_RETURNED_LINES) {
      throw rejected(
          SourceAccessException.Reason.RANGE_TOO_LARGE,
          "Requested source range exceeds the line limit");
    }
    return new Range(start, end);
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is not available", exception);
    }
  }

  private static SourceAccessException rejected(
      SourceAccessException.Reason reason, String message) {
    return new SourceAccessException(reason, message);
  }

  private record Range(int start, int end) {}
}
