package io.legacypilot.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.application.port.ProjectMemoryRepository;
import io.legacypilot.domain.memory.ProjectMemory;
import io.legacypilot.domain.memory.ProjectMemory.Change;
import io.legacypilot.domain.memory.ProjectMemory.Job;
import io.legacypilot.domain.memory.ProjectMemory.Settings;
import io.legacypilot.domain.memory.ProjectMemory.Snapshot;
import io.legacypilot.domain.memory.ProjectMemory.Source;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Project locks serialize quotas, idempotency, versions and immutable context snapshots. */
public final class JdbcProjectMemoryRepository implements ProjectMemoryRepository {

  private final JdbcClient jdbc;

  private final ObjectMapper mapper;

  private final TransactionTemplate transactions;

  private final Clock clock;

  public JdbcProjectMemoryRepository(
      JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate transactions, Clock clock) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.transactions = transactions;
    this.clock = clock;
  }

  private void project(String id, boolean lock) {
    jdbc.sql(
            "SELECT id FROM projects WHERE id=:id AND removed_at IS NULL"
                + (lock ? " FOR UPDATE" : ""))
        .param("id", id)
        .query(String.class)
        .optional()
        .orElseThrow(() -> new ResourceNotFoundException("Project", id));
  }

  @Override
  public Settings settings(String project) {
    project(project, false);
    return jdbc.sql("SELECT * FROM memory_settings WHERE project_id=:p")
        .param("p", project)
        .query(
            (r, n) ->
                new Settings(
                    r.getBoolean("enabled"),
                    r.getBoolean("automatic_candidates"),
                    r.getLong("version")))
        .optional()
        .orElse(new Settings(true, false, 0));
  }

  @Override
  public Settings settings(String project, Settings value, String actor, String key) {
    return transactions.execute(
        s -> {
          project(project, true);
          var fingerprint = hash("settings:" + actor + ":" + json(value));
          var replay = replay(project, key, fingerprint, Settings.class);
          if (replay.isPresent()) {
            return replay.get();
          }
          var previous = settings(project);
          if (previous.version() != value.version()) {
            throw new IllegalStateException("记忆设置已更新，请刷新");
          }
          var result =
              new Settings(value.enabled(), value.automaticCandidates(), previous.version() + 1);
          if (previous.version() == 0) {
            jdbc.sql("INSERT INTO memory_settings VALUES (:p,:e,:a,:v,:since)")
                .param("p", project)
                .param("e", result.enabled())
                .param("a", result.automaticCandidates())
                .param("v", result.version())
                .param("since", Timestamp.from(clock.instant()))
                .update();
          } else {
            jdbc.sql(
                    "UPDATE memory_settings SET enabled=:e,automatic_candidates=:a,version="
                        + ":v,candidate_since=:since WHERE project_id=:p")
                .param("p", project)
                .param("e", result.enabled())
                .param("a", result.automaticCandidates())
                .param("v", result.version())
                .param("since", Timestamp.from(clock.instant()))
                .update();
          }
          event(project, null, result.version(), actor, "SETTINGS");
          request(project, key, fingerprint, result);
          return result;
        });
  }

  @Override
  public List<ProjectMemory> list(String project) {
    project(project, false);
    return jdbc
        .sql(
            "SELECT v.payload FROM memory_entries e JOIN memory_versions v ON v.ent"
                + "ry_id=e.id AND v.version=e.current_version WHERE e.project_id=:p ORDER"
                + " BY e.updated_at DESC,e.id")
        .param("p", project)
        .query(String.class)
        .list()
        .stream()
        .map(x -> read(x, ProjectMemory.class))
        .toList();
  }

  @Override
  public List<ProjectMemory> active(String project) {
    project(project, false);
    return jdbc
        .sql(
            """
        SELECT v.payload FROM memory_entries e JOIN memory_versions v
        ON v.entry_id=e.id AND v.version=e.current_version
        WHERE e.project_id=:p AND e.status='ACTIVE' ORDER BY e.id LIMIT 500
        """)
        .param("p", project)
        .query(String.class)
        .list()
        .stream()
        .map(x -> read(x, ProjectMemory.class))
        .toList();
  }

  @Override
  public ProjectMemory get(String project, String id) {
    project(project, false);
    return jdbc.sql(
            "SELECT v.payload FROM memory_entries e JOIN memory_versions v ON v.ent"
                + "ry_id=e.id AND v.version=e.current_version WHERE e.id=:id AND e.projec"
                + "t_id=:p")
        .param("id", id)
        .param("p", project)
        .query(String.class)
        .optional()
        .map(x -> read(x, ProjectMemory.class))
        .orElseThrow(() -> new ResourceNotFoundException("Memory", id));
  }

  @Override
  public List<ProjectMemory> versions(String project, String id) {
    get(project, id);
    return jdbc
        .sql("SELECT payload FROM memory_versions WHERE entry_id=:id ORDER BY versio" + "n DESC")
        .param("id", id)
        .query(String.class)
        .list()
        .stream()
        .map(x -> read(x, ProjectMemory.class))
        .toList();
  }

  @Override
  public ProjectMemory save(
      String project,
      String id,
      Change change,
      List<Source> sources,
      String revision,
      String verification,
      String actor,
      String key) {
    return transactions.execute(
        s -> {
          project(project, true);
          var fingerprint = hash(actor + ":" + id + ":" + json(change));
          var replay = replay(project, key, fingerprint, ProjectMemory.class);
          if (replay.isPresent()) {
            return replay.get();
          }
          var now = clock.instant();
          ProjectMemory old = id == null ? null : get(project, id);
          if (old != null && old.version() != change.expectedVersion()) {
            throw new IllegalStateException("条目已更新，请刷新后重试");
          }
          var action = change.action();
          if (old != null && (old.status().equals("DELETED") || old.status().equals("REJECTED"))) {
            throw new IllegalStateException("已删除或拒绝的条目不可恢复，请明确重新保存");
          }
          String state =
              switch (action) {
                case "DELETE" -> "DELETED";
                case "DISABLE" -> "DISABLED";
                case "REJECT" -> "REJECTED";
                case "SAVE", "CONFIRM" -> change.suggested() ? "SUGGESTED" : "ACTIVE";
                default -> throw new IllegalArgumentException("Unknown memory operation");
              };
          if (old == null && !action.equals("SAVE")) {
            throw new IllegalArgumentException("Memory id required");
          }
          if (action.equals("REJECT") && !old.status().equals("SUGGESTED")) {
            throw new IllegalStateException("只能拒绝候选");
          }
          var all = list(project);
          if (state.equals("SUGGESTED")
              && change.sourceTurnId() != null
              && all.stream()
                  .anyMatch(
                      x ->
                          SetHolder.SUPPRESSED.contains(x.status())
                              && x.sources().stream()
                                  .anyMatch(src -> change.sourceTurnId().equals(src.turnId())))) {
            throw new IllegalStateException("来源已被拒绝或删除，不再自动提取");
          }
          var contentHash = hash(change.content());
          if (old == null && SetHolder.LIVE.contains(state)) {
            var duplicate =
                all.stream()
                    .filter(
                        x ->
                            x.status().equals(state)
                                && x.content().equals(change.content())
                                && x.kind().equals(change.kind()))
                    .findFirst();
            if (duplicate.isPresent()) {
              request(project, key, fingerprint, duplicate.get());
              return duplicate.get();
            }
          }
          if (state.equals("ACTIVE")
              && all.stream()
                  .anyMatch(
                      x ->
                          !x.id().equals(id)
                              && x.status().equals("ACTIVE")
                              && x.topic().equalsIgnoreCase(change.topic()))) {
            throw new IllegalStateException("同主题已有有效记忆，请编辑原条目以明确替换或区分主题");
          }
          long count =
              all.stream().filter(x -> x.status().equals(state) && !x.id().equals(id)).count();
          if ((state.equals("ACTIVE") && count >= 500)
              || (state.equals("SUGGESTED") && count >= 200)) {
            throw new IllegalStateException("项目记忆已达容量上限，请先清理");
          }
          String entryId = old == null ? "memory-" + UUID.randomUUID() : id;
          long version = old == null ? 1 : old.version() + 1;
          Instant expiry =
              state.equals("SUGGESTED")
                  ? now.plus(Duration.ofDays(30))
                  : change.kind().equals("VERIFIED_PROCEDURE")
                      ? now.plus(Duration.ofDays(90))
                      : null;
          var result =
              new ProjectMemory(
                  entryId,
                  project,
                  change.kind(),
                  change.topic(),
                  state,
                  version,
                  change.content(),
                  change.conditions(),
                  revision,
                  verification,
                  sources,
                  old == null ? actor : old.createdBy(),
                  state.equals("ACTIVE") ? actor : "",
                  old == null ? now : old.createdAt(),
                  now,
                  expiry);
          if (old == null) {
            jdbc.sql(
                    "INSERT INTO memory_entries (id,project_id,status,current_version,kind,"
                        + "topic,source_id,content_hash,created_by,confirmed_by,created_at,update"
                        + "d_at,expires_at) VALUES (:id,:p,:s,:v,:k,:topic,:source,:hash,:creator"
                        + ",:actor,:created,:now,:expiry)")
                .param("id", entryId)
                .param("p", project)
                .param("s", state)
                .param("v", version)
                .param("k", result.kind())
                .param("topic", result.topic())
                .param("source", change.sourceTurnId(), java.sql.Types.VARCHAR)
                .param("hash", contentHash)
                .param("creator", actor)
                .param("actor", result.confirmedBy())
                .param("created", Timestamp.from(now))
                .param("now", Timestamp.from(now))
                .param(
                    "expiry",
                    expiry == null ? null : Timestamp.from(expiry),
                    java.sql.Types.TIMESTAMP)
                .update();
          } else {
            jdbc.sql(
                    "UPDATE memory_entries SET status=:s,current_version=:v,kind=:k,topic=:"
                        + "topic,content_hash=:hash,confirmed_by=:actor,updated_at=:now,expires_a"
                        + "t=:expiry WHERE id=:id")
                .param("id", entryId)
                .param("s", state)
                .param("v", version)
                .param("k", result.kind())
                .param("topic", result.topic())
                .param("hash", contentHash)
                .param("actor", result.confirmedBy())
                .param("now", Timestamp.from(now))
                .param(
                    "expiry",
                    expiry == null ? null : Timestamp.from(expiry),
                    java.sql.Types.TIMESTAMP)
                .update();
          }
          jdbc.sql("INSERT INTO memory_versions VALUES (:id,:v,:payload)")
              .param("id", entryId)
              .param("v", version)
              .param("payload", json(result))
              .update();
          for (int i = 0; i < sources.size(); i++) {
            jdbc.sql("INSERT INTO memory_sources VALUES (:id,:v,:n,:payload)")
                .param("id", entryId)
                .param("v", version)
                .param("n", i)
                .param("payload", json(sources.get(i)))
                .update();
          }
          if (state.equals("DELETED") || state.equals("REJECTED")) {
            for (var source : sources) {
              if (source.turnId() != null) {
                jdbc.sql(
                        """
                        UPDATE memory_jobs SET state='SUPPRESSED',reason='source deleted or rejected'
                        WHERE project_id=:p AND source_id=:source
                        """)
                    .param("p", project)
                    .param("source", source.turnId())
                    .update();
              }
            }
          }
          event(project, entryId, version, actor, action);
          request(project, key, fingerprint, result);
          return result;
        });
  }

  @Override
  public Optional<Snapshot> snapshot(String turn) {
    return jdbc.sql("SELECT payload FROM memory_snapshots WHERE turn_id=:id")
        .param("id", turn)
        .query(String.class)
        .optional()
        .map(x -> read(x, Snapshot.class));
  }

  @Override
  public Snapshot snapshot(Snapshot value) {
    return transactions.execute(
        s -> {
          project(value.projectId(), true);
          var existing = snapshot(value.turnId());
          if (existing.isPresent()) {
            return existing.get();
          }
          // Recheck selected versions under the same project lock as writes.
          var selected =
              value.items().stream()
                  .filter(
                      item -> {
                        var entry = get(value.projectId(), item.id());
                        return entry.status().equals("ACTIVE")
                            && entry.version() == item.version()
                            && (entry.expiresAt() == null
                                || entry.expiresAt().isAfter(clock.instant()));
                      })
                  .toList();
          var result =
              new Snapshot(
                  value.turnId(),
                  value.projectId(),
                  value.status(),
                  selected,
                  value.reason(),
                  value.createdAt());
          jdbc.sql("INSERT INTO memory_snapshots VALUES (:turn,:p,:payload)")
              .param("turn", value.turnId())
              .param("p", value.projectId())
              .param("payload", json(result))
              .update();
          var actor =
              jdbc.sql("SELECT actor FROM conversation_turns WHERE id=:turn")
                  .param("turn", value.turnId())
                  .query(String.class)
                  .single();
          for (var item : selected) {
            event(value.projectId(), item.id(), item.version(), actor, "RECALL");
          }
          return result;
        });
  }

  @Override
  public List<Map<String, Object>> events(String project, String id) {
    get(project, id);
    return jdbc.sql(
            "SELECT version,actor,action,created_at FROM memory_events WHERE projec"
                + "t_id=:p AND entry_id=:id ORDER BY created_at DESC,id LIMIT 200")
        .param("p", project)
        .param("id", id)
        .query(
            (r, n) ->
                Map.<String, Object>of(
                    "version",
                    r.getLong(1),
                    "actor",
                    r.getString(2),
                    "action",
                    r.getString(3),
                    "createdAt",
                    r.getTimestamp(4).toInstant().toString()))
        .list();
  }

  @Override
  public void enqueue(String project, String source) {
    transactions.executeWithoutResult(
        s -> {
          project(project, true);
          if (!settings(project).automaticCandidates()) {
            return;
          }
          if (jdbc.sql(
                      "SELECT COUNT(*) FROM memory_jobs WHERE project_id=:p AND source_id=:s "
                          + "AND extractor_version=1")
                  .param("p", project)
                  .param("s", source)
                  .query(Integer.class)
                  .single()
              > 0) {
            return;
          }
          if (jdbc.sql("SELECT COUNT(*) FROM memory_jobs WHERE state IN ('QUEUED','PROCESSING')")
                  .query(Integer.class)
                  .single()
              >= 1000) {
            return;
          }
          var now = Timestamp.from(clock.instant());
          jdbc.sql(
                  "INSERT INTO memory_jobs VALUES (:id,:p,:s,1,'QUEUED',0,0,0,0,NULL,NULL"
                      + ",'',:now,:now)")
              .param("id", "memory-job-" + UUID.randomUUID())
              .param("p", project)
              .param("s", source)
              .param("now", now)
              .update();
        });
  }

  @Override
  public List<String> pendingJobs() {
    return jdbc.sql(
            "SELECT j.id FROM memory_jobs j JOIN projects p ON p.id=j.project_id WH"
                + "ERE p.removed_at IS NULL AND (j.state='QUEUED' OR (j.state='PROCESSING"
                + "' AND j.lease_expires_at<:now)) ORDER BY j.created_at LIMIT 20")
        .param("now", Timestamp.from(clock.instant()))
        .query(String.class)
        .list();
  }

  @Override
  public Optional<Job> claim(String id, String owner) {
    return transactions.execute(
        s -> {
          var raw =
              jdbc.sql("SELECT * FROM memory_jobs WHERE id=:id FOR UPDATE")
                  .param("id", id)
                  .query(
                      (r, n) ->
                          new Job(
                              r.getString("id"),
                              r.getString("project_id"),
                              r.getString("source_id"),
                              r.getString("state"),
                              r.getInt("attempts"),
                              r.getInt("calls"),
                              r.getLong("elapsed_millis"),
                              r.getLong("tokens"),
                              r.getString("owner"),
                              r.getTimestamp("lease_expires_at") == null
                                  ? null
                                  : r.getTimestamp("lease_expires_at").toInstant()))
                  .optional();
          if (raw.isEmpty()) {
            return raw;
          }
          var job = raw.get();
          if (!job.state().equals("QUEUED")
              && !(job.state().equals("PROCESSING")
                  && job.leaseExpiresAt().isBefore(clock.instant()))) {
            return Optional.empty();
          }
          if (job.attempts() >= 1 && job.state().equals("PROCESSING")
              || job.calls() >= 3
              || job.elapsedMillis() >= 30000) {
            jdbc.sql(
                    "UPDATE memory_jobs SET state='FAILED',reason='recovery budget exhauste"
                        + "d' WHERE id=:id")
                .param("id", id)
                .update();
            return Optional.empty();
          }
          var lease = clock.instant().plusSeconds(45);
          jdbc.sql(
                  "UPDATE memory_jobs SET state='PROCESSING',owner=:o,attempts=attempts+1"
                      + ",lease_expires_at=:lease,updated_at=:now WHERE id=:id")
              .param("id", id)
              .param("o", owner)
              .param("lease", Timestamp.from(lease))
              .param("now", Timestamp.from(clock.instant()))
              .update();
          return Optional.of(
              new Job(
                  id,
                  job.projectId(),
                  job.sourceId(),
                  "PROCESSING",
                  job.attempts() + 1,
                  job.calls(),
                  job.elapsedMillis(),
                  job.tokens(),
                  owner,
                  lease));
        });
  }

  @Override
  public void reserveJobCall(String id, String owner, int dailyCalls, long dailyTokens) {
    transactions.executeWithoutResult(
        s -> {
          var budget =
              jdbc.sql(
                      "SELECT usage_day,calls,tokens FROM memory_model_budget WHERE id=1 FOR "
                          + "UPDATE")
                  .query(
                      (r, n) ->
                          java.util.List.of(
                              r.getString(1),
                              Long.toString(r.getLong(2)),
                              Long.toString(r.getLong(3))))
                  .single();
          var day = clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString();
          long calls = day.equals(budget.get(0)) ? Long.parseLong(budget.get(1)) : 0;
          long tokens = day.equals(budget.get(0)) ? Long.parseLong(budget.get(2)) : 0;
          if (calls >= dailyCalls || tokens >= dailyTokens) {
            throw new IllegalStateException("daily memory budget exhausted");
          }
          if (jdbc.sql(
                      "UPDATE memory_jobs SET calls=calls+1 WHERE id=:id AND owner=:o AND sta"
                          + "te='PROCESSING' AND calls<3 AND lease_expires_at>:now")
                  .param("id", id)
                  .param("o", owner)
                  .param("now", Timestamp.from(clock.instant()))
                  .update()
              != 1) {
            throw new IllegalStateException("memory call budget or lease exhausted");
          }
          jdbc.sql("UPDATE memory_model_budget SET usage_day=:d,calls=:c,tokens=:t WHERE id=1")
              .param("d", day)
              .param("c", calls + 1)
              .param("t", tokens)
              .update();
        });
  }

  @Override
  public void jobUsage(String id, String owner, int calls, long elapsed, long tokens) {
    jdbc.sql("UPDATE memory_model_budget SET tokens=tokens+:t WHERE id=1")
        .param("t", tokens)
        .update();
    if (jdbc.sql(
                "UPDATE memory_jobs SET calls=calls+:c,elapsed_millis=elapsed_millis+:e"
                    + ",tokens=tokens+:t WHERE id=:id AND owner=:o AND state='PROCESSING'")
            .param("id", id)
            .param("o", owner)
            .param("c", calls)
            .param("e", elapsed)
            .param("t", tokens)
            .update()
        != 1) {
      throw new IllegalStateException("记忆提取租约已失效");
    }
  }

  @Override
  public void finishJob(String id, String owner, String state, String reason) {
    jdbc.sql(
            "UPDATE memory_jobs SET state=:s,reason=:r,updated_at=:now WHERE id=:id"
                + " AND owner=:o AND state='PROCESSING'")
        .param("id", id)
        .param("o", owner)
        .param("s", state)
        .param("r", reason)
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  private void event(String p, String id, long version, String actor, String action) {
    jdbc.sql("INSERT INTO memory_events VALUES (:event,:p,:id,:v,:a,:action,:now)")
        .param("event", UUID.randomUUID().toString())
        .param("p", p)
        .param("id", id, java.sql.Types.VARCHAR)
        .param("v", version)
        .param("a", actor)
        .param("action", action)
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  private <T> Optional<T> replay(String p, String key, String fingerprint, Class<T> type) {
    if (key == null || key.isBlank() || key.length() > 128) {
      throw new IllegalArgumentException("Idempotency-Key is required (maximum 128 characters)");
    }
    return jdbc.sql(
            "SELECT request_hash,response_json FROM memory_requests WHERE project_i"
                + "d=:p AND request_key=:k")
        .param("p", p)
        .param("k", key)
        .query(
            (r, n) -> {
              if (!r.getString(1).equals(fingerprint)) {
                throw new IllegalStateException("幂等键已用于不同请求");
              }
              return read(r.getString(2), type);
            })
        .optional();
  }

  private void request(String p, String key, String fingerprint, Object value) {
    jdbc.sql("INSERT INTO memory_requests VALUES (:p,:k,:h,:v)")
        .param("p", p)
        .param("k", key)
        .param("h", fingerprint)
        .param("v", json(value))
        .update();
  }

  private String json(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Unable to encode memory", e);
    }
  }

  private <T> T read(String value, Class<T> type) {
    try {
      return mapper.readValue(value, type);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Unable to decode memory", e);
    }
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class SetHolder {

    static final java.util.Set<String> LIVE = java.util.Set.of("ACTIVE", "SUGGESTED");

    static final java.util.Set<String> SUPPRESSED = java.util.Set.of("DELETED", "REJECTED");
  }
}
