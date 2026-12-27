package io.legacypilot.observability;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** A document-backed claim, bound to the immutable materials used by a particular run. */
public record LibraryEvidence(
    String citationId,
    String snapshotDigest,
    String projectId,
    String documentId,
    String versionId,
    String title,
    String section,
    int startLine,
    int endLine,
    String excerpt,
    String excerptSha256,
    String claim) {

  public LibraryEvidence {
    Objects.requireNonNull(citationId);
    Objects.requireNonNull(snapshotDigest);
    Objects.requireNonNull(projectId);
    Objects.requireNonNull(documentId);
    Objects.requireNonNull(versionId);
    Objects.requireNonNull(title);
    section = Objects.requireNonNullElse(section, "");
    Objects.requireNonNull(excerpt);
    Objects.requireNonNull(excerptSha256);
    Objects.requireNonNull(claim);
    if (citationId.isBlank()
        || snapshotDigest.isBlank()
        || projectId.isBlank()
        || documentId.isBlank()
        || versionId.isBlank()
        || title.isBlank()
        || excerpt.isBlank()
        || claim.isBlank()
        || startLine < 1
        || endLine < startLine
        || !excerptSha256.matches("[0-9a-f]{64}")
        || !excerptSha256.equals(sha256(excerpt))) {
      throw new IllegalArgumentException("library evidence is invalid");
    }
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is not available", exception);
    }
  }
}
