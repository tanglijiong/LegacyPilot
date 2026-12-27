package io.legacypilot.context;

/** A bounded input estimate, not a model-specific tokenizer. Includes metadata at call sites. */
public final class InputBudget {
  private InputBudget() {}

  public static int estimate(String value) {
    if (value == null || value.isEmpty()) {
      return 0;
    }
    long units = 0;
    var points = value.codePoints().iterator();
    while (points.hasNext()) {
      int point = points.nextInt();
      var script = Character.UnicodeScript.of(point);
      if (script == Character.UnicodeScript.HAN
          || script == Character.UnicodeScript.HANGUL
          || script == Character.UnicodeScript.HIRAGANA
          || script == Character.UnicodeScript.KATAKANA) {
        units += 9;
      } else if (point > 0xFFFF) {
        units += 12;
      } else {
        units += 2;
      }
    }
    return (int) Math.min(Integer.MAX_VALUE, (units + 5) / 6);
  }

  public static void require(int maximumTokens, int outputReserve, String... parts) {
    long total = outputReserve;
    for (var part : parts) {
      total += estimate(part);
    }
    if (total > maximumTokens) {
      throw new IllegalStateException("输入材料超过当前模型上下文预算，请缩小问题或减少指定资料");
    }
  }
}
