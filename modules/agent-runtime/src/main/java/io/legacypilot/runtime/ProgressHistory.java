package io.legacypilot.runtime;

import java.util.ArrayList;
import java.util.List;

/** Stores only bounded action/result digests, including repeated successful reads. */
public final class ProgressHistory {

  private ProgressHistory() {}

  public static List<String> append(List<String> previous, String digest) {
    var history = new ArrayList<>(previous);
    history.add(digest);
    return List.copyOf(history.subList(Math.max(0, history.size() - 4), history.size()));
  }

  public static boolean stalled(List<String> history) {
    int n = history.size();
    return n >= 2 && history.get(n - 1).equals(history.get(n - 2))
        || n >= 4
            && history.get(n - 1).equals(history.get(n - 3))
            && history.get(n - 2).equals(history.get(n - 4));
  }
}
