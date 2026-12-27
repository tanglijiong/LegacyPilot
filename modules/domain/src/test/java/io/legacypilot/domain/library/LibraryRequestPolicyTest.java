package io.legacypilot.domain.library;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class LibraryRequestPolicyTest {
  @Test
  void recognizesTheSameLatestVersionRequirementInEitherWordOrder() {
    for (var request :
        List.of("根据刚更新的规范修改转账限额", "规范刚更新，请按它修改", "请按最新接口说明实现", "这份手册新上传了，检查实现", "刚上传的资料规定什么")) {
      assertTrue(ProjectLibrary.requiresLatestDocuments(request), request);
      assertTrue(ProjectLibrary.requiresDocuments(request), request);
    }
    assertFalse(ProjectLibrary.requiresLatestDocuments("最新源码有哪些变更"));
    assertFalse(ProjectLibrary.requiresLatestDocuments("按规范修改限额"));
    assertTrue(ProjectLibrary.requiresDocuments("按规范修改限额"));
    assertFalse(ProjectLibrary.requiresDocuments("你好"));
    assertFalse(ProjectLibrary.requiresDocuments(null));
  }
}
