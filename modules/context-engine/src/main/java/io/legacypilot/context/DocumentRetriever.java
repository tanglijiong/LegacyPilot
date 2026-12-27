package io.legacypilot.context;

import io.legacypilot.domain.library.ProjectLibrary.Chunk;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** BM25 over an already project/version-scoped immutable corpus. No global top-K filtering. */
public final class DocumentRetriever {

  /** Immutable derived search data; its caller must first fix the allowed project/version set. */
  public static final class Prepared {
    private final List<Indexed> indexed;
    private final Map<String, Integer> documentFrequencies;
    private final double averageLength;

    private Prepared(
        List<Indexed> indexed, Map<String, Integer> frequencies, double averageLength) {
      this.indexed = List.copyOf(indexed);
      this.documentFrequencies = Map.copyOf(frequencies);
      this.averageLength = averageLength;
    }
  }

  public Prepared prepare(List<Chunk> corpus) {
    var indexed =
        corpus.stream()
            .map(
                chunk -> {
                  var frequencies =
                      frequencies(chunk.title() + " " + chunk.section() + " " + chunk.text());
                  return new Indexed(
                      chunk,
                      Map.copyOf(frequencies),
                      Set.copyOf(terms(chunk.title() + " " + chunk.section())),
                      frequencies.values().stream().mapToInt(Integer::intValue).sum());
                })
            .toList();
    var documentFrequencies = new HashMap<String, Integer>();
    for (var item : indexed) {
      item.terms().keySet().forEach(term -> documentFrequencies.merge(term, 1, Integer::sum));
    }
    return new Prepared(
        indexed,
        documentFrequencies,
        indexed.stream().mapToInt(Indexed::length).average().orElse(1));
  }

  public List<Chunk> retrieve(List<Chunk> corpus, String query, int limit) {
    return retrieve(prepare(corpus), query, limit);
  }

  public List<Chunk> retrieve(Prepared corpus, String query, int limit) {
    var terms = new LinkedHashSet<>(terms(query));
    var common =
        Set.of(
            "项目", "资料", "文档", "什么", "这个", "哪些", "如何", "请问", "可以", "我们", "是否", "根据", "进行", "中的",
            "一下", "以及", "有关", "相关");
    terms.removeAll(common);
    if (terms.isEmpty() || corpus.indexed.isEmpty() || limit < 1) {
      return List.of();
    }
    var indexed = corpus.indexed;
    var frequencies = corpus.documentFrequencies;
    double averageLength = corpus.averageLength;
    var scored = new ArrayList<Scored>();
    for (var item : indexed) {
      // A shared single Han character does not make a document relevant to a sentence.
      if (terms.stream()
          .filter(t -> t.codePointCount(0, t.length()) > 1)
          .noneMatch(item.terms()::containsKey)) {
        continue;
      }
      var length = item.length();
      double score = 0;
      for (var term : terms) {
        var tf = item.terms().getOrDefault(term, 0);
        if (tf == 0) {
          continue;
        }
        var df = frequencies.get(term);
        var idf = Math.log(1 + (indexed.size() - df + 0.5) / (df + 0.5));
        var weight = term.codePointCount(0, term.length()) == 1 ? 0.3 : 1.0;
        score += weight * idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * length / averageLength));
        if (item.titleTerms().contains(term)) {
          score += idf;
        }
      }
      if (score > 0) {
        scored.add(new Scored(item.chunk(), score));
      }
    }
    return scored.stream()
        .sorted(
            Comparator.comparingDouble(Scored::score).reversed().thenComparing(x -> x.chunk().id()))
        .limit(Math.min(limit, 30))
        .map(Scored::chunk)
        .toList();
  }

  static List<String> terms(String text) {
    if (text == null) {
      return List.of();
    }
    var normalized = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
    var result = new ArrayList<String>();
    for (var token : normalized.split("[^\\p{L}\\p{N}_]+")) {
      if (token.isBlank()) {
        continue;
      }
      var cps = token.codePoints().toArray();
      var latin = new StringBuilder();
      for (int i = 0; i < cps.length; i++) {
        if (Character.UnicodeScript.of(cps[i]) == Character.UnicodeScript.HAN) {
          if (!latin.isEmpty()) {
            result.add(latin.toString());
            latin.setLength(0);
          }
          result.add(new String(cps, i, 1));
          if (i + 1 < cps.length
              && Character.UnicodeScript.of(cps[i + 1]) == Character.UnicodeScript.HAN) {
            result.add(new String(cps, i, 2));
          }
        } else {
          latin.appendCodePoint(cps[i]);
        }
      }
      if (!latin.isEmpty()) {
        result.add(latin.toString());
      }
    }
    return result;
  }

  private static Map<String, Integer> frequencies(String text) {
    var result = new HashMap<String, Integer>();
    for (var term : terms(text)) {
      result.merge(term, 1, Integer::sum);
    }
    return result;
  }

  private record Indexed(
      Chunk chunk, Map<String, Integer> terms, Set<String> titleTerms, int length) {}

  private record Scored(Chunk chunk, double score) {}
}
