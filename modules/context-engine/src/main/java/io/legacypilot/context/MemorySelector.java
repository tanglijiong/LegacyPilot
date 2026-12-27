package io.legacypilot.context;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded lexical recall, including Chinese bigrams and code identifiers. No model calls. */
public final class MemorySelector {

  public record Candidate(String id, String topic, String content, boolean rule) {}

  private record Scored(Candidate candidate, int score) {}

  private static final Pattern WORD = Pattern.compile("[a-z0-9_./-]{2,}|[\\p{IsHan}]+");

  public List<String> select(String query, List<Candidate> candidates, int tokenBudget) {
    var terms = terms(query);
    var ranked =
        candidates.stream()
            .map(
                c -> {
                  var topic = terms(c.topic());
                  var body = terms(c.content());
                  int score = 0;
                  for (var word : terms) {
                    if (topic.contains(word)) {
                      score += 5;
                    }
                    if (body.contains(word)) {
                      score++;
                    }
                  }
                  return new Scored(c, score);
                })
            .filter(s -> s.score() > 0 || s.candidate().rule())
            .sorted(
                Comparator.<Scored>comparingInt(s -> s.score() + (s.candidate().rule() ? 2 : 0))
                    .reversed()
                    .thenComparing(s -> s.candidate().id()))
            .toList();
    int threshold =
        ranked.isEmpty()
            ? Integer.MAX_VALUE
            : Math.max(2, (int) Math.ceil(ranked.getFirst().score() * .65));
    var selected = new ArrayList<String>();
    int used = 0;
    for (var item : ranked) {
      if (item.score() < threshold && !item.candidate().rule()) {
        continue;
      }
      int size =
          TokenEstimator.conservative()
                  .estimate(item.candidate().topic() + item.candidate().content())
              + 80;
      if (selected.size() >= 8) {
        break;
      }
      if (used + size <= tokenBudget) {
        selected.add(item.candidate().id());
        used += size;
      }
    }
    return List.copyOf(selected);
  }

  private static Set<String> terms(String value) {
    var result = new HashSet<String>();
    var text = value.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
    var matcher = WORD.matcher(text);
    while (matcher.find()) {
      var word = matcher.group();
      result.add(word);
      if (word.codePoints()
          .allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
        var points = word.codePoints().toArray();
        for (int i = 0; i < points.length - 1; i++) {
          result.add(new String(points, i, 2));
        }
      }
    }
    return result;
  }
}
