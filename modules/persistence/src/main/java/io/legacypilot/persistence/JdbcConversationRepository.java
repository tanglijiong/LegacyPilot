package io.legacypilot.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.application.error.ResourceNotFoundException;
import io.legacypilot.application.port.ConversationRegistry;
import io.legacypilot.domain.conversation.Conversation;
import io.legacypilot.domain.conversation.ConversationTurn;
import io.legacypilot.domain.library.ProjectLibrary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable ordered turns. Conversation row locks serialize acceptance and task creation. */
public final class JdbcConversationRepository implements ConversationRegistry {

  private final JdbcClient jdbc;

  private final ObjectMapper mapper;

  private final TransactionTemplate transactions;

  private final Clock clock;

  public JdbcConversationRepository(
      JdbcClient jdbc, ObjectMapper mapper, TransactionTemplate transactions, Clock clock) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.transactions = transactions;
    this.clock = clock;
  }

  @Override
  public void require(String id, String projectId) {
    if (!java.util.Objects.equals(get(id).projectId(), projectId)) {
      throw new IllegalArgumentException("conversation must belong to the same project");
    }
  }

  public List<String> unlinkedTasks() {
    return jdbc.sql(
            """
            SELECT t.id FROM tasks t JOIN projects p ON p.id=t.project_id LEFT JOIN conversation_turns c ON
            c.task_id=t.id WHERE c.id IS NULL AND p.removed_at IS NULL ORDER BY t.created_at,t.id
            """)
        .query(String.class)
        .list();
  }

  public Conversation create(String projectId) {
    var id = "conversation-" + UUID.randomUUID();
    ensure(id, projectId, "新对话");
    return get(id);
  }

  @Override
  public void ensure(String id, String projectId, String title) {
    transactions.executeWithoutResult(
        ignored -> {
          // Project locks also serialize legacy task creation for a new conversation.
          if (projectId != null) {
            jdbc.sql("SELECT id FROM projects WHERE id = :id AND removed_at IS NULL FOR UPDATE")
                .param("id", projectId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new ResourceNotFoundException("Project", projectId));
          }
          var existing = find(id);
          if (existing != null) {
            if (!java.util.Objects.equals(existing.projectId(), projectId)) {
              throw new IllegalArgumentException("conversation must belong to the same project");
            }
            return;
          }
          jdbc.sql(
                  """
                  INSERT INTO conversations (id,title,project_id,created_at,updated_at) VALUES
                  (:id,:title,:project,:now,:now)
                  """)
              .param("id", id)
              .param("title", title.substring(0, Math.min(200, title.length())))
              .param("project", projectId, java.sql.Types.VARCHAR)
              .param("now", Timestamp.from(clock.instant()))
              .update();
        });
  }

  public Conversation get(String id) {
    var value = find(id);
    if (value == null) {
      throw new ResourceNotFoundException("Conversation", id);
    }
    return value;
  }

  private Conversation find(String id) {
    return jdbc.sql("SELECT * FROM conversations WHERE id=:id")
        .param("id", id)
        .query(this::conversation)
        .optional()
        .orElse(null);
  }

  public List<Conversation> list() {
    return jdbc.sql(
            """
            SELECT c.* FROM conversations c LEFT JOIN projects p ON p.id=c.project_id WHERE c.project_id IS NULL
            OR p.removed_at IS NULL ORDER BY c.updated_at DESC,c.id
            """)
        .query(this::conversation)
        .list();
  }

  public Conversation bind(String id, String projectId) {
    return transactions.execute(
        ignored -> {
          lock(id);
          jdbc.sql("SELECT id FROM projects WHERE id=:id AND removed_at IS NULL")
              .param("id", projectId)
              .query(String.class)
              .optional()
              .orElseThrow(() -> new ResourceNotFoundException("Project", projectId));
          var value = get(id);
          if (value.projectId() != null && !value.projectId().equals(projectId)) {
            throw new IllegalStateException("请为其他项目新建对话");
          }
          jdbc.sql("UPDATE conversations SET project_id=:project,updated_at=:now WHERE id=:id")
              .param("project", projectId)
              .param("now", Timestamp.from(clock.instant()))
              .param("id", id)
              .update();
          return get(id);
        });
  }

  public void lock(String id) {
    jdbc.sql("SELECT id FROM conversations WHERE id=:id FOR UPDATE")
        .param("id", id)
        .query(String.class)
        .optional()
        .orElseThrow(() -> new ResourceNotFoundException("Conversation", id));
  }

  public ConversationTurn accept(
      String id, String preference, String content, String key, String actor) {
    return accept(id, preference, content, key, actor, ProjectLibrary.Selection.auto());
  }

  public ConversationTurn accept(
      String id,
      String preference,
      String content,
      String key,
      String actor,
      ProjectLibrary.Selection library) {
    var selection = library == null ? ProjectLibrary.Selection.auto() : library;
    return transactions.execute(
        ignored -> {
          lock(id);
          var existing =
              jdbc.sql(
                      "SELECT * FROM conversation_turns WHERE conversation_id=:id AND idempotency_key=:key")
                  .param("id", id)
                  .param("key", key)
                  .query(this::mapTurn)
                  .optional();
          if (existing.isPresent()) {
            var value = existing.get();
            if (!value.content().equals(content)
                || !value.preference().equals(preference)
                || !value.library().equals(selection)) {
              throw new IllegalStateException("幂等键已用于不同的消息");
            }
            return value;
          }
          var sequence =
              jdbc.sql(
                      "SELECT COALESCE(MAX(sequence_number),0)+1 FROM conversation_turns WHERE conversation_id=:id")
                  .param("id", id)
                  .query(Long.class)
                  .single();
          var turnId = "turn-" + UUID.randomUUID();
          jdbc.sql(
                  """
                  INSERT INTO conversation_turns (id, conversation_id, sequence_number, preference,
                  actor, content, status, error_text, idempotency_key, attempts, created_at,
                  updated_at, library_json) VALUES (:turn, :id, :seq, :preference, :actor, :content, 'QUEUED', '',
                  :key, 0, :now, :now, :library)
                  """)
              .param("turn", turnId)
              .param("id", id)
              .param("seq", sequence)
              .param("preference", preference)
              .param("content", content)
              .param("library", encode(selection))
              .param("actor", actor)
              .param("key", key)
              .param("now", Timestamp.from(clock.instant()))
              .update();
          jdbc.sql(
                  """
                  UPDATE conversations SET title=CASE WHEN title='新对话' THEN :title ELSE title END, updated_at=:now
                  WHERE id=:id
                  """)
              .param("title", content.substring(0, Math.min(200, content.length())))
              .param("now", Timestamp.from(clock.instant()))
              .param("id", id)
              .update();
          return turn(turnId);
        });
  }

  public ConversationTurn turn(String id) {
    return jdbc.sql("SELECT * FROM conversation_turns WHERE id=:id")
        .param("id", id)
        .query(this::mapTurn)
        .optional()
        .orElseThrow(() -> new ResourceNotFoundException("Turn", id));
  }

  public List<ConversationTurn> turns(String id, long after, int limit) {
    get(id);
    return jdbc.sql(
            """
            SELECT * FROM conversation_turns WHERE conversation_id=:id AND sequence_number>:after ORDER BY
            sequence_number LIMIT :limit
            """)
        .param("id", id)
        .param("after", after)
        .param("limit", limit)
        .query(this::mapTurn)
        .list();
  }

  public List<ConversationTurn> recent(String id, long before) {
    return jdbc.sql(
            """
            SELECT * FROM conversation_turns WHERE conversation_id=:id AND sequence_number<:before ORDER BY
            sequence_number DESC LIMIT 6
            """)
        .param("id", id)
        .param("before", before)
        .query(this::mapTurn)
        .list()
        .reversed();
  }

  public List<String> claimable() {
    return jdbc.sql(
            """
            SELECT t.id FROM conversation_turns t WHERE (t.status='QUEUED' OR (t.status='PROCESSING' AND
            t.lease_expires_at<:now)) AND NOT EXISTS (SELECT 1 FROM conversation_turns p WHERE
            p.conversation_id=t.conversation_id AND p.sequence_number<t.sequence_number AND p.status IN
            ('QUEUED','PROCESSING')) ORDER BY t.created_at LIMIT 100
            """)
        .param("now", Timestamp.from(clock.instant()))
        .query(String.class)
        .list();
  }

  public boolean claim(String id, String owner) {
    return Boolean.TRUE.equals(
        transactions.execute(
            ignored -> {
              var value = turn(id);
              lock(value.conversationId());
              var earlier =
                  jdbc.sql(
                          """
                          SELECT COUNT(*) FROM conversation_turns WHERE conversation_id=:id AND sequence_number<:seq AND
                          status IN ('QUEUED','PROCESSING')
                          """)
                      .param("id", value.conversationId())
                      .param("seq", value.sequence())
                      .query(Long.class)
                      .single();
              if (earlier > 0) {
                return false;
              }
              return jdbc.sql(
                          """
                      UPDATE conversation_turns SET
                      status='PROCESSING',owner=:owner,attempts=attempts+1,lease_expires_at=:lease,updated_at=:now WHERE
                      id=:id AND (status='QUEUED' OR (status='PROCESSING' AND lease_expires_at<:now))
                      """)
                      .param("owner", owner)
                      .param("lease", Timestamp.from(clock.instant().plusSeconds(150)))
                      .param("now", Timestamp.from(clock.instant()))
                      .param("id", id)
                      .update()
                  == 1;
            }));
  }

  public void result(String id, String owner, ConversationTurn.Result result, boolean complete) {
    jdbc.sql(
            """
            UPDATE conversation_turns SET result_json=:result,status=:status,updated_at=:now WHERE id=:id AND
            owner=:owner AND status='PROCESSING'
            """)
        .param("result", encode(result))
        .param("status", complete ? "COMPLETED" : "PROCESSING")
        .param("now", Timestamp.from(clock.instant()))
        .param("id", id)
        .param("owner", owner)
        .update();
  }

  public void link(String id, String taskId, String runId) {
    jdbc.sql("UPDATE conversation_turns SET task_id=:task,run_id=:run WHERE id=:id")
        .param("task", taskId)
        .param("run", runId, java.sql.Types.VARCHAR)
        .param("id", id)
        .update();
  }

  public void fail(String id, String owner, String error) {
    jdbc.sql(
            """
            UPDATE conversation_turns SET status='FAILED',error_text=:error,updated_at=:now WHERE id=:id AND
            owner=:owner AND status='PROCESSING'
            """)
        .param("error", error.substring(0, Math.min(2048, error.length())))
        .param("now", Timestamp.from(clock.instant()))
        .param("id", id)
        .param("owner", owner)
        .update();
  }

  public void importTask(
      String id, String conversationId, String preference, String content, Instant createdAt) {
    transactions.executeWithoutResult(
        ignored -> {
          lock(conversationId);
          if (jdbc.sql("SELECT COUNT(*) FROM conversation_turns WHERE task_id=:task")
                  .param("task", id)
                  .query(Long.class)
                  .single()
              > 0) {
            return;
          }
          var value = accept(conversationId, preference, content, "legacy-" + id, "legacy");
          jdbc.sql(
                  "UPDATE conversation_turns SET status='COMPLETED',task_id=:task,created_at=:created WHERE id=:id")
              .param("task", id)
              .param("created", Timestamp.from(createdAt))
              .param("id", value.id())
              .update();
        });
  }

  public <T> T inConversation(String id, java.util.function.Supplier<T> action) {
    return transactions.execute(
        ignored -> {
          lock(id);
          return action.get();
        });
  }

  @Override
  public <T> T withExecutionSlot(
      String id, String excludedRun, java.util.function.Supplier<T> action) {
    return inConversation(
        id,
        () -> {
          if (activeRun(id, excludedRun).isPresent()) {
            throw new IllegalStateException("当前会话还有未结束的任务，请等待或取消后再执行");
          }
          return action.get();
        });
  }

  public <T> T withRunSlot(String runId, java.util.function.Supplier<T> action) {
    var id =
        jdbc.sql(
                "SELECT t.conversation_id FROM tasks t JOIN task_runs r ON r.task_id=t.id WHERE r.id=:id")
            .param("id", runId)
            .query(String.class)
            .optional();
    return id.map(value -> withExecutionSlot(value, runId, action)).orElseGet(action);
  }

  public java.util.Optional<ConversationTurn> byTask(String taskId) {
    return jdbc.sql("SELECT * FROM conversation_turns WHERE task_id=:id")
        .param("id", taskId)
        .query(this::mapTurn)
        .optional();
  }

  public String actor(String id) {
    return jdbc.sql("SELECT actor FROM conversation_turns WHERE id=:id")
        .param("id", id)
        .query(String.class)
        .single();
  }

  public java.util.Optional<io.legacypilot.domain.run.TaskRun> activeRun(
      String id, String excludedRun) {
    var value =
        jdbc.sql(
                """
                SELECT r.id FROM task_runs r JOIN tasks t ON r.task_id=t.id WHERE t.conversation_id=:id AND r.status
                NOT IN ('SUCCEEDED','FAILED','CANCELLED') AND (:excluded IS NULL OR r.id<>:excluded) ORDER BY
                r.created_at LIMIT 1
                """)
            .param("id", id)
            .param("excluded", excludedRun, java.sql.Types.VARCHAR)
            .query(String.class)
            .optional();
    return value.flatMap(
        runId ->
            new JdbcTaskRunRepository(jdbc).findById(new io.legacypilot.domain.run.RunId(runId)));
  }

  private String encode(Object result) {
    try {
      return mapper.writeValueAsString(result);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Unable to encode conversation result", exception);
    }
  }

  private Conversation conversation(ResultSet rs, int row) throws SQLException {
    return new Conversation(
        rs.getString("id"),
        rs.getString("title"),
        rs.getString("project_id"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant());
  }

  private ConversationTurn mapTurn(ResultSet rs, int row) throws SQLException {
    ConversationTurn.Result result = null;
    ProjectLibrary.Selection selection = ProjectLibrary.Selection.auto();
    try {
      if (rs.getString("result_json") != null) {
        result = mapper.readValue(rs.getString("result_json"), ConversationTurn.Result.class);
      }
      if (rs.getString("library_json") != null) {
        selection = mapper.readValue(rs.getString("library_json"), ProjectLibrary.Selection.class);
      }
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("Unable to decode conversation result", exception);
    }
    var lease = rs.getTimestamp("lease_expires_at");
    return new ConversationTurn(
        rs.getString("id"),
        rs.getString("conversation_id"),
        rs.getLong("sequence_number"),
        rs.getString("preference"),
        rs.getString("content"),
        rs.getString("status"),
        result,
        rs.getString("task_id"),
        rs.getString("run_id"),
        rs.getString("error_text"),
        rs.getInt("attempts"),
        rs.getString("owner"),
        lease == null ? null : lease.toInstant(),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        selection);
  }
}
