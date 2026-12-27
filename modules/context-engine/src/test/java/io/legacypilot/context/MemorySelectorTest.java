package io.legacypilot.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class MemorySelectorTest {

  @Test
  void recallsChineseAndCodeIdentifiersWithinBudget() {
    var selector = new MemorySelector();
    var values =
        List.of(
            new MemorySelector.Candidate("a", "新增依赖", "新增依赖先说明理由", true),
            new MemorySelector.Candidate("b", "OrderService 限额", "调用 checkLimit 方法", false),
            new MemorySelector.Candidate("c", "咖啡", "喜欢拿铁", false));
    assertEquals(List.of("a"), selector.select("依赖如何处理", values, 300));
    assertTrue(selector.select("checkLimit in OrderService", values, 300).contains("b"));
    assertFalse(selector.select("checkLimit", values, 300).contains("c"));
    assertTrue(selector.select("OrderService", values, 1).isEmpty());
    assertEquals(
        8,
        selector
            .select(
                "内容",
                java.util.stream.IntStream.range(0, 30)
                    .mapToObj(i -> new MemorySelector.Candidate("id" + i, "内容", "内容", false))
                    .toList(),
                1500)
            .size());
  }
}
