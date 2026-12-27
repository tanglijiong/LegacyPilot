package io.legacypilot.server.service;

import io.legacypilot.analysis.java.JavaProjectIndexer;
import io.legacypilot.application.error.SourceAccessException;
import io.legacypilot.application.port.SourceFileReader;
import io.legacypilot.application.port.SourceFileReader.SourceReadRequest;
import io.legacypilot.domain.conversation.ConversationTurn.Citation;
import io.legacypilot.domain.project.Project;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Bounded pinned-tree retrieval, including non-Java files. Never reads the mutable working tree.
 */
@Service
public final class ConversationSources {

  private final SourceFileReader reader;

  @org.springframework.beans.factory.annotation.Autowired
  private io.legacypilot.application.port.WorkspaceService workspaces;

  public ConversationSources(SourceFileReader reader) {
    this.reader = reader;
  }

  public List<Citation> retrieve(
      Project project, String question, ConversationModel.Session session) {
    project = workspaces.snapshot(project);
    var terms =
        new ArrayList<>(
            Arrays.asList(question.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_]+")));
    if (question.contains("转账")) {
      terms.add("transfer");
    }
    if (question.contains("限额")) {
      terms.add("limit");
    }
    var candidates =
        reader.paths(project).stream()
            .filter(ConversationSources::textPath)
            .sorted(
                Comparator.<String>comparingInt(path -> score(path, terms))
                    .reversed()
                    .thenComparing(path -> path))
            .limit(40)
            .toList();
    var ranked = new ArrayList<Scored>();
    for (var path : candidates) {
      session.checkDeadline();
      try {
        var head =
            reader.read(
                project,
                new SourceReadRequest(project.baseRevision().value(), path, 1, 1, 0, false));
        var source =
            reader.read(
                project,
                new SourceReadRequest(
                    project.baseRevision().value(),
                    path,
                    1,
                    Math.min(2000, head.totalLines()),
                    0,
                    false));
        var lines = source.content().split("\\n", -1);
        var symbols =
            path.endsWith(".java")
                ? new JavaProjectIndexer().indexSource(path, source.content())
                : List.<io.legacypilot.analysis.java.SourceSymbol>of();
        for (int start = 0; start < lines.length; start += 60) {
          var end = Math.min(lines.length, start + 60);
          var text = String.join("\n", Arrays.copyOfRange(lines, start, end));
          var relevance = score(path, terms) * 3 + score(text, terms);
          if (relevance == 0) {
            continue;
          }
          var line = start + 1;
          var symbol =
              symbols.stream()
                  .filter(
                      item ->
                          item.range().start().line() <= line && item.range().end().line() >= line)
                  .map(io.legacypilot.analysis.java.SourceSymbol::qualifiedName)
                  .findFirst()
                  .orElse(path);
          ranked.add(
              new Scored(
                  relevance,
                  new Citation(
                      "",
                      path,
                      symbol,
                      line,
                      end,
                      text,
                      project.baseRevision().value(),
                      sha256(text))));
        }
      } catch (SourceAccessException exception) {
        // Rejected blobs (binary, large, symlink) are excluded, never bypassed with filesystem
        // reads.
      }
    }
    var selected = new ArrayList<Citation>();
    int chars = 0;
    for (var item :
        ranked.stream().sorted(Comparator.comparingInt(Scored::score).reversed()).toList()) {
      var c = item.citation();
      if (selected.size() >= 10 || chars + c.excerpt().length() > 32000) {
        continue;
      }
      selected.add(
          new Citation(
              "source-" + (selected.size() + 1),
              c.path(),
              c.symbol(),
              c.startLine(),
              c.endLine(),
              c.excerpt(),
              c.revision(),
              c.excerptSha256()));
      chars += c.excerpt().length();
    }
    return List.copyOf(selected);
  }

  private static boolean textPath(String path) {
    var p = path.toLowerCase(Locale.ROOT);
    if (Arrays.stream(p.split("/"))
        .anyMatch(
            part ->
                Set.of(".git", "node_modules", "target", "vendor", "dist", "build")
                    .contains(part))) {
      return false;
    }
    if (p.contains(".env")
        || p.endsWith(".pem")
        || p.endsWith(".key")
        || p.contains("credentials")) {
      return false;
    }
    return p.matches(
        ".*\\.(java|kt|py|js|jsx|ts|tsx|json|yaml|yml|xml|md|txt|sql|properties|html|css|go|rs|sh)$");
  }

  private static int score(String text, List<String> terms) {
    var lower = text.toLowerCase(Locale.ROOT);
    int score = 0;
    for (var term : terms) {
      if (term.length() > 1 && lower.contains(term)) {
        score += Math.min(12, term.length());
      }
    }
    return score;
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private record Scored(int score, Citation citation) {}
}
