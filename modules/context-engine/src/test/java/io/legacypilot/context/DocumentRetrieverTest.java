package io.legacypilot.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.Chunk;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentRetrieverTest {

  Chunk chunk(String id, String title, String text) {
    return new Chunk(
        id, "p1", "d" + id, "v" + id, title, "", 1, 1, text, ProjectLibrary.sha256(text), 0);
  }

  @Test
  void retrievesContinuousChineseAndMixedIdentifiersWithinProvidedCorpus() {
    var transfer =
        chunk("1", "转账规范", "普通用户每日转账限额为十万元。TransferService 调用 /api/transfers，错误码 LIMIT_EXCEEDED。");
    var login = chunk("2", "登录规范", "登录失败达到五次时锁定账号。");
    var retriever = new DocumentRetriever();
    assertEquals(
        transfer, retriever.retrieve(List.of(transfer, login), "普通用户每日转账限额是多少", 8).getFirst());
    assertEquals(
        transfer,
        retriever
            .retrieve(List.of(transfer, login), "TransferService /api/transfers LIMIT_EXCEEDED", 8)
            .getFirst());
    assertTrue(retriever.retrieve(List.of(login), "转账限额", 8).isEmpty());
    assertTrue(retriever.retrieve(List.of(transfer, login), "火星温度与海洋盐度", 8).isEmpty());
    assertTrue(retriever.retrieve(List.of(transfer, login), "这个项目有哪些资料", 8).isEmpty());
  }

  @Test
  void preparedIndexPreservesRankingAndDoesNotObserveMutableInputOrExpandItsScope() {
    var transfer = chunk("1", "转账规范", "转账按付款账户每日累计限额十万元，错误码 LIMIT_EXCEEDED。");
    var login = chunk("2", "登录规范", "登录锁定三十分钟。");
    var input = new java.util.ArrayList<>(List.of(transfer));
    var retriever = new DocumentRetriever();
    var fixed = retriever.prepare(input);
    input.add(login);
    assertTrue(retriever.retrieve(fixed, "登录锁定", 8).isEmpty());
    for (var query : List.of("转账每日限额", "LIMIT_EXCEEDED", "付款账户")) {
      assertEquals(
          retriever.retrieve(List.of(transfer), query, 8), retriever.retrieve(fixed, query, 8));
    }
    assertTrue(retriever.retrieve(fixed, "转账", 0).isEmpty());
    assertTrue(retriever.retrieve(retriever.prepare(List.of()), "转账", 8).isEmpty());
  }
}
