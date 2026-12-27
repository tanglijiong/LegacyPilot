package io.legacypilot.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.tool.spi.ActionDigests;

/** Binds approval to the same plan and immutable project materials shown to the agent. */
public final class ApprovalDigests {
  private ApprovalDigests() {}

  public static String plan(ObjectMapper mapper, AgentRunRequest request, ChangePlan plan) {
    if (request == null || request.librarySnapshot() == null) {
      return ActionDigests.create("change_plan", mapper.valueToTree(plan));
    }
    var basis = mapper.createObjectNode();
    basis.set("plan", mapper.valueToTree(plan));
    basis.put("librarySnapshotDigest", request.librarySnapshot().digest());
    return ActionDigests.create("change_plan", basis);
  }
}
