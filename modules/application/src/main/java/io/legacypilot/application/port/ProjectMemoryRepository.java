package io.legacypilot.application.port;

import io.legacypilot.domain.memory.ProjectMemory;
import io.legacypilot.domain.memory.ProjectMemory.Change;
import io.legacypilot.domain.memory.ProjectMemory.Job;
import io.legacypilot.domain.memory.ProjectMemory.Settings;
import io.legacypilot.domain.memory.ProjectMemory.Snapshot;
import io.legacypilot.domain.memory.ProjectMemory.Source;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ProjectMemoryRepository {
  Settings settings(String project);

  Settings settings(String project, Settings settings, String actor, String key);

  List<ProjectMemory> list(String project);

  List<ProjectMemory> active(String project);

  ProjectMemory get(String project, String id);

  ProjectMemory save(
      String project,
      String id,
      Change change,
      List<Source> sources,
      String revision,
      String verification,
      String actor,
      String key);

  Optional<Snapshot> snapshot(String turnId);

  Snapshot snapshot(Snapshot value);

  List<Map<String, Object>> events(String project, String id);

  List<ProjectMemory> versions(String project, String id);

  void enqueue(String project, String sourceId);

  List<String> pendingJobs();

  Optional<Job> claim(String id, String owner);

  void reserveJobCall(String id, String owner, int dailyCalls, long dailyTokens);

  void jobUsage(String id, String owner, int calls, long elapsedMillis, long tokens);

  void finishJob(String id, String owner, String state, String reason);
}
