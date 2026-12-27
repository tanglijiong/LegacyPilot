package io.legacypilot.context;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class InputBudgetTest {
  @Test
  void includesChineseAndRequestMetadataInTheSharedInputLimit() {
    var chinese = "每日转账限额与接口规范".repeat(100);
    assertTrue(InputBudget.estimate(chinese) > chinese.length());
    assertDoesNotThrow(() -> InputBudget.require(12000, 1024, chinese, "schema", "instructions"));
    assertThrows(
        IllegalStateException.class,
        () ->
            InputBudget.require(12000, 1024, chinese.repeat(6), chinese, "schema", "instructions"));
    assertThrows(IllegalStateException.class, () -> InputBudget.require(1024, 1024, "metadata"));
  }
}
