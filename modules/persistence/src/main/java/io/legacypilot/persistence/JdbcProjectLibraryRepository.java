package io.legacypilot.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.domain.library.ProjectLibrary.Chunk;
import io.legacypilot.domain.library.ProjectLibrary.Document;
import io.legacypilot.domain.library.ProjectLibrary.Job;
import io.legacypilot.domain.library.ProjectLibrary.Preview;
import io.legacypilot.domain.library.ProjectLibrary.Snapshot;
import io.legacypilot.domain.library.ProjectLibrary.Version;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** All writes and evidence selection use the same project row lock. */
public final class JdbcProjectLibraryRepository {

  private final JdbcClient jdbc;

  private final ObjectMapper mapper;

  private final TransactionTemplate transactions;

  public JdbcProjectLibraryRepository(
      JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate transactions) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.transactions = transactions;
  }

  public void project(String project) {
    jdbc.sql("SELECT id FROM projects WHERE id=:p AND removed_at IS NULL")
        .param("p", project)
        .query(String.class)
        .optional()
        .orElseThrow(() -> new ResourceNotFoundException("Project", project));
  }

  public <T> T locked(String project, Supplier<T> operation) {
    return transactions.execute(
        status -> {
          jdbc.sql("SELECT id FROM projects WHERE id=:p AND removed_at IS NULL FOR UPDATE")
              .param("p", project)
              .query(String.class)
              .optional()
              .orElseThrow(() -> new ResourceNotFoundException("Project", project));
          return operation.get();
        });
  }

  public String json(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("资料状态无法序列化", e);
    }
  }

  public <T> T read(String value, Class<T> type) {
    try {
      return mapper.readValue(value, type);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("资料状态损坏，请恢复备份", e);
    }
  }

  public List<Document> documents(String project) {
    project(project);
    return jdbc
        .sql("SELECT payload FROM library_documents WHERE project_id=:p ORDER BY id")
        .param("p", project)
        .query(String.class)
        .list()
        .stream()
        .map(s -> read(s, Document.class))
        .toList();
  }

  public Document document(String project, String id) {
    project(project);
    return jdbc.sql("SELECT payload FROM library_documents WHERE project_id=:p AND id=:id")
        .param("p", project)
        .param("id", id)
        .query(String.class)
        .optional()
        .map(s -> read(s, Document.class))
        .orElseThrow(() -> new ResourceNotFoundException("Library document", id));
  }

  public void save(Document value) {
    var args =
        Map.<String, Object>of(
            "id",
            value.id(),
            "p",
            value.projectId(),
            "e",
            value.enabled(),
            "d",
            value.deleted(),
            "v",
            value.version(),
            "current",
            value.currentVersionId() == null ? "" : value.currentVersionId(),
            "body",
            json(value));
    var changed =
        jdbc.sql(
                "UPDATE library_documents SET enabled=:e,deleted=:d,version=:v,"
                    + "current_version_id=:current,payload=:body WHERE project_id=:p AND id=:id")
            .params(args)
            .update();
    if (changed == 0) {
      jdbc.sql(
              "INSERT INTO library_documents "
                  + "(id,project_id,enabled,deleted,version,current_version_id,payload)"
                  + " VALUES (:id,:p,:e,:d,:v,:current,:body)")
          .params(args)
          .update();
    }
  }

  public List<Version> versions(String project, String document) {
    document(project, document);
    return jdbc
        .sql(
            "SELECT payload FROM library_versions WHERE project_id=:p AND document_id=:d"
                + " ORDER BY version_number DESC")
        .param("p", project)
        .param("d", document)
        .query(String.class)
        .list()
        .stream()
        .map(s -> read(s, Version.class))
        .toList();
  }

  public Version version(String project, String id) {
    project(project);
    return jdbc.sql("SELECT payload FROM library_versions WHERE project_id=:p AND id=:id")
        .param("p", project)
        .param("id", id)
        .query(String.class)
        .optional()
        .map(s -> read(s, Version.class))
        .orElseThrow(() -> new ResourceNotFoundException("Library version", id));
  }

  public void save(Version value) {
    var args =
        Map.<String, Object>of(
            "id",
            value.id(),
            "p",
            value.projectId(),
            "d",
            value.documentId(),
            "n",
            value.number(),
            "s",
            value.status(),
            "sha",
            value.originalSha256(),
            "bytes",
            value.bytes(),
            "body",
            json(value));
    var changed =
        jdbc.sql(
                "UPDATE library_versions SET state=:s,payload=:body WHERE project_id=:p AND id=:id")
            .params(args)
            .update();
    if (changed == 0) {
      jdbc.sql(
              "INSERT INTO library_versions "
                  + "(id,project_id,document_id,version_number,state,original_sha256,original_bytes,payload)"
                  + " VALUES (:id,:p,:d,:n,:s,:sha,:bytes,:body)")
          .params(args)
          .update();
    }
  }

  public List<Chunk> chunks(String project, String version) {
    version(project, version);
    return jdbc
        .sql("SELECT payload FROM library_chunks WHERE project_id=:p AND version_id=:v ORDER BY id")
        .param("p", project)
        .param("v", version)
        .query(String.class)
        .list()
        .stream()
        .map(s -> read(s, Chunk.class))
        .sorted(java.util.Comparator.comparingInt(Chunk::ordinal))
        .toList();
  }

  public void addChunks(List<Chunk> chunks) {
    for (var chunk : chunks) {
      jdbc.sql("INSERT INTO library_chunks VALUES (:id,:p,:v,:body)")
          .param("id", chunk.id())
          .param("p", chunk.projectId())
          .param("v", chunk.versionId())
          .param("body", json(chunk))
          .update();
    }
  }

  public long storedBytes(String project) {
    long total =
        jdbc.sql("SELECT COALESCE(SUM(original_bytes),0) FROM library_versions WHERE project_id=:p")
            .param("p", project)
            .query(Long.class)
            .single();
    // Four bytes per character conservatively includes all UTF-8 text and JSON metadata.
    for (var table :
        List.of(
            "library_documents",
            "library_versions",
            "library_chunks",
            "library_jobs",
            "library_snapshots",
            "library_requests",
            "library_previews")) {
      total +=
          jdbc.sql(
                      "SELECT COALESCE(SUM(CAST(LENGTH(payload) AS BIGINT)),0) FROM "
                          + table
                          + " WHERE project_id=:p")
                  .param("p", project)
                  .query(Long.class)
                  .single()
              * 4L;
    }
    return total;
  }

  public int queuedCount() {
    return jdbc.sql("SELECT COUNT(*) FROM library_jobs WHERE state IN ('QUEUED','PARSING')")
        .query(Integer.class)
        .single();
  }

  public int chunkCount(String project) {
    return jdbc.sql(
            "SELECT COUNT(*) FROM library_chunks c JOIN library_documents d"
                + " ON d.current_version_id=c.version_id AND d.project_id=c.project_id"
                + " WHERE c.project_id=:p AND d.deleted=FALSE AND d.enabled=TRUE")
        .param("p", project)
        .query(Integer.class)
        .single();
  }

  public List<Job> jobs(String project, String document) {
    project(project);
    return jdbc
        .sql(
            "SELECT payload FROM library_jobs WHERE project_id=:p"
                + (document == null ? "" : " AND document_id=:d")
                + " ORDER BY id DESC")
        .param("p", project)
        .param("d", document)
        .query(String.class)
        .list()
        .stream()
        .map(s -> read(s, Job.class))
        .sorted(java.util.Comparator.comparing(Job::updatedAt).reversed())
        .toList();
  }

  public Job job(String project, String id) {
    project(project);
    return jdbc.sql("SELECT payload FROM library_jobs WHERE project_id=:p AND id=:id")
        .param("p", project)
        .param("id", id)
        .query(String.class)
        .optional()
        .map(s -> read(s, Job.class))
        .orElseThrow(() -> new ResourceNotFoundException("Library job", id));
  }

  public List<Job> claimable(Instant now) {
    return jdbc
        .sql(
            "SELECT j.payload FROM library_jobs j JOIN projects p ON p.id=j.project_id"
                + " WHERE p.removed_at IS NULL AND (j.state='QUEUED' OR"
                + " (j.state='PARSING' AND j.lease_expires_at<:now)) ORDER BY j.id LIMIT 50")
        .param("now", Timestamp.from(now))
        .query(String.class)
        .list()
        .stream()
        .map(s -> read(s, Job.class))
        .toList();
  }

  public boolean owns(String id, String owner) {
    return jdbc.sql(
                "SELECT COUNT(*) FROM library_jobs WHERE id=:id AND owner=:owner AND state='PARSING'")
            .param("id", id)
            .param("owner", owner)
            .query(Integer.class)
            .single()
        == 1;
  }

  public boolean claim(Job value, String owner, Instant now, Instant lease) {
    return jdbc.sql(
                "UPDATE library_jobs SET state='PARSING',attempts=:a,owner=:owner,"
                    + "lease_expires_at=:lease,payload=:body WHERE id=:id AND project_id=:p AND"
                    + " (state='QUEUED' OR (state='PARSING' AND lease_expires_at<:now))")
            .param("a", value.attempts())
            .param("owner", owner)
            .param("lease", Timestamp.from(lease))
            .param("body", json(value))
            .param("id", value.id())
            .param("p", value.projectId())
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public void save(Job value, String owner, Instant lease) {
    var args = new java.util.HashMap<String, Object>();
    args.put("id", value.id());
    args.put("p", value.projectId());
    args.put("d", value.documentId());
    args.put("v", value.versionId());
    args.put("s", value.status());
    args.put("a", value.attempts());
    args.put("owner", owner);
    args.put("lease", lease == null ? null : Timestamp.from(lease));
    args.put("body", json(value));
    var changed =
        jdbc.sql(
                "UPDATE library_jobs SET state=:s,attempts=:a,owner=:owner,"
                    + "lease_expires_at=:lease,payload=:body WHERE project_id=:p AND id=:id")
            .params(args)
            .update();
    if (changed == 0) {
      jdbc.sql("INSERT INTO library_jobs VALUES" + " (:id,:p,:d,:v,:s,:a,:owner,:lease,:body)")
          .params(args)
          .update();
    }
  }

  public Optional<Snapshot> snapshot(String type, String id) {
    return jdbc.sql("SELECT payload FROM library_snapshots WHERE owner_type=:type AND owner_id=:id")
        .param("type", type)
        .param("id", id)
        .query(String.class)
        .optional()
        .map(s -> read(s, Snapshot.class));
  }

  public void save(Snapshot value) {
    jdbc.sql("INSERT INTO library_snapshots VALUES (:type,:id,:p,:body)")
        .param("type", value.ownerType())
        .param("id", value.ownerId())
        .param("p", value.projectId())
        .param("body", json(value))
        .update();
  }

  public boolean enabled(String project) {
    project(project);
    return jdbc.sql("SELECT enabled FROM library_settings WHERE project_id=:p")
        .param("p", project)
        .query(Boolean.class)
        .optional()
        .orElse(true);
  }

  public long settingsVersion(String project) {
    return jdbc.sql("SELECT version FROM library_settings WHERE project_id=:p")
        .param("p", project)
        .query(Long.class)
        .optional()
        .orElse(0L);
  }

  public void settings(String project, boolean enabled, long version) {
    var args = Map.of("p", project, "e", enabled, "v", version);
    if (jdbc.sql("UPDATE library_settings SET enabled=:e,version=:v WHERE project_id=:p")
            .params(args)
            .update()
        == 0) {
      jdbc.sql("INSERT INTO library_settings VALUES (:p,:e,:v)").params(args).update();
    }
  }

  public Preview preview(String project, String id, Instant now) {
    project(project);
    return jdbc.sql(
            "SELECT payload FROM library_previews WHERE project_id=:p AND id=:id AND expires_at>:now")
        .param("p", project)
        .param("id", id)
        .param("now", Timestamp.from(now))
        .query(String.class)
        .optional()
        .map(s -> read(s, Preview.class))
        .orElseThrow(() -> new IllegalArgumentException("目录预览已过期，请重新选择目录"));
  }

  public void save(Preview value) {
    jdbc.sql("INSERT INTO library_previews VALUES (:id,:p,:expires,:body)")
        .param("id", value.id())
        .param("p", value.projectId())
        .param("expires", Timestamp.from(value.expiresAt()))
        .param("body", json(value))
        .update();
  }

  public <T> Optional<T> replay(String project, String key, String hash, Class<T> type) {
    return jdbc.sql(
            "SELECT request_hash,payload FROM library_requests WHERE project_id=:p AND request_key=:key")
        .param("p", project)
        .param("key", key)
        .query(
            (r, n) -> {
              if (!hash.equals(r.getString("request_hash"))) {
                throw new IllegalStateException("幂等键已用于不同的资料操作");
              }
              return read(r.getString("payload"), type);
            })
        .optional();
  }

  public void remember(String project, String key, String hash, Object result) {
    jdbc.sql("INSERT INTO library_requests VALUES (:p,:key,:hash,:body)")
        .param("p", project)
        .param("key", key)
        .param("hash", hash)
        .param("body", json(result))
        .update();
  }

  public void event(String project, String actor, String action, String target, Instant now) {
    jdbc.sql("INSERT INTO library_events VALUES (:id,:p,:actor,:action,:target,:now)")
        .param("id", "le-" + UUID.randomUUID())
        .param("p", project)
        .param("actor", actor)
        .param("action", action)
        .param("target", target)
        .param("now", Timestamp.from(now))
        .update();
  }
}
