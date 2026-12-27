package io.legacypilot.server.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.context.DocumentRetriever;
import io.legacypilot.context.InputBudget;
import io.legacypilot.domain.library.ProjectLibrary;
import io.legacypilot.domain.library.ProjectLibrary.Chunk;
import io.legacypilot.domain.library.ProjectLibrary.Selection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.ToIntFunction;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Controlled synthetic retrieval benchmark; this does not assess a model's answers. */
class ProjectLibraryRecallTest {

  private static final String PROJECT = "recall-project";
  private static final int CANDIDATE_LIMIT = 8;
  private static final int TOKEN_BUDGET = 2000;
  private static final int REPETITIONS = 3;
  private static final double MINIMUM_RECALL = 0.90;
  private static final double MINIMUM_PACKED_RECALL = 0.85;
  private static final String DATASET_VERSION = "synthetic-project-library-40-v1";

  @TempDir Path temporary;

  @Test
  void evaluatesFortyFixedQuestionsAgainstImportedDocumentsAndBudgetedSnapshots() throws Exception {
    var mapper = new ObjectMapper().findAndRegisterModules();
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:recall-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    Flyway.configure().dataSource(source).load().migrate();
    var jdbc = JdbcClient.create(source);
    jdbc.sql(
            "INSERT INTO projects (id,source,repository_path,base_revision,registered_at)"
                + " VALUES (:id,'synthetic-fixture','fixture','abc',:now)")
        .param("id", PROJECT)
        .param("now", Timestamp.from(Instant.now()))
        .update();
    var library =
        new ProjectLibraryService(
            jdbc, mapper, source, Clock.systemUTC(), temporary.resolve("storage"));
    try {
      var documents = documents();
      var questions = questions();
      assertEquals(40, questions.size());
      assertEquals(24, questions.stream().filter(q -> q.category().equals("DOCUMENT")).count());
      assertEquals(
          8, questions.stream().filter(q -> q.category().equals("CODE_COMPARISON")).count());
      assertEquals(8, questions.stream().filter(q -> q.category().equals("UNANSWERABLE")).count());
      assertEquals(40, questions.stream().map(Question::id).distinct().count());

      var documentKeys = new HashMap<String, String>();
      for (var document : documents) {
        var imported =
            library.upload(
                PROJECT,
                null,
                document.key() + ".md",
                document.markdown().getBytes(StandardCharsets.UTF_8),
                document.title(),
                null,
                null,
                null,
                "evaluation",
                "import-" + document.key());
        library.process(PROJECT, imported.job().id());
        assertEquals("READY", library.get(PROJECT, imported.document().id()).status());
        documentKeys.put(imported.document().id(), document.key());
      }
      var corpus =
          jdbc
              .sql("SELECT payload FROM library_chunks WHERE project_id=:project ORDER BY id")
              .param("project", PROJECT)
              .query(String.class)
              .list()
              .stream()
              .map(payload -> decode(mapper, payload))
              .toList();
      // Labels are checked against saved parser output, never supplied by the answer/retrieval
      // fixture.
      for (var question : questions) {
        for (var required : question.required()) {
          assertEquals(
              1,
              corpus.stream().filter(chunk -> matches(required, chunk, documentKeys)).count(),
              question.id() + " must name exactly one existing source fragment: " + required);
        }
      }

      var retriever = new DocumentRetriever();
      var runs = new ArrayList<RunResult>();
      for (int repetition = 1; repetition <= REPETITIONS; repetition++) {
        var outcomes = new ArrayList<QuestionResult>();
        for (var question : questions) {
          long candidateStart = System.nanoTime();
          var candidates = retriever.retrieve(corpus, question.query(), CANDIDATE_LIMIT);
          double candidateMillis = (System.nanoTime() - candidateStart) / 1_000_000.0;
          long packedStart = System.nanoTime();
          var snapshot =
              library.recall(
                  PROJECT,
                  "TURN",
                  "evaluation-" + repetition + "-" + question.id(),
                  question.query(),
                  Selection.auto(),
                  TOKEN_BUDGET);
          double packedMillis = (System.nanoTime() - packedStart) / 1_000_000.0;
          ProjectLibrary.validateSnapshot(snapshot);
          assertTrue(snapshot.tokens() <= TOKEN_BUDGET);
          assertEquals(InputBudget.estimate(library.context(snapshot)), snapshot.tokens());
          assertTrue(library.context(snapshot).length() <= 8000);
          assertTrue(snapshot.chunks().size() <= 8);
          var candidateMissing = missing(question, candidates, documentKeys);
          var packedMissing = missing(question, snapshot.chunks(), documentKeys);
          outcomes.add(
              new QuestionResult(
                  question,
                  question.required().size() - candidateMissing.size(),
                  question.required().size() - packedMissing.size(),
                  candidateMissing,
                  packedMissing,
                  candidateMillis,
                  packedMillis,
                  candidates.stream().map(chunk -> evidence(chunk, documentKeys)).toList(),
                  snapshot.chunks().stream().map(chunk -> evidence(chunk, documentKeys)).toList(),
                  snapshot.tokens(),
                  snapshot.omissions(),
                  snapshot.digest()));
        }
        runs.add(new RunResult(repetition, summary(outcomes), outcomes));
      }
      var allOutcomes = runs.stream().flatMap(run -> run.questions().stream()).toList();
      var summary = summary(allOutcomes);
      var report =
          new EvaluationReport(
              DATASET_VERSION,
              Instant.now(),
              "Controlled synthetic corpus, hand-authored fixed questions and exact required-source"
                  + " annotations. Retrieval only: no model calls, answer correctness, production"
                  + " distribution, or maximum-capacity latency claims.",
              "Recall@8 and packed recall are micro-averaged required source-fragment coverage over"
                  + " 32 answerable questions. Complete-question rates additionally require every"
                  + " labeled fragment. The 8 unsupported questions have no positive labels; their"
                  + " nonempty-candidate rates expose lexical over-retrieval, not answer accuracy."
                  + " Packing uses the actual service's top-30/diversity/2000 estimated-token path.",
              corpus.size(),
              CANDIDATE_LIMIT,
              TOKEN_BUDGET,
              MINIMUM_RECALL,
              MINIMUM_PACKED_RECALL,
              documents,
              questions,
              runs,
              summary);
      var reportPath = Path.of("target", "project-library-recall-evaluation.json");
      Files.createDirectories(reportPath.getParent());
      mapper.writerWithDefaultPrettyPrinter().writeValue(reportPath.toFile(), report);

      // Persist the complete evidence before asserting so a failed benchmark remains inspectable.
      assertAll(
          () ->
              assertTrue(
                  runs.stream().allMatch(run -> run.summary().recallAt8() >= MINIMUM_RECALL),
                  "Recall@8 below 90%; inspect " + reportPath.toAbsolutePath()),
          () ->
              assertTrue(
                  runs.stream()
                      .allMatch(run -> run.summary().packedRecall() >= MINIMUM_PACKED_RECALL),
                  "Packed necessary-fragment recall below 85%; inspect "
                      + reportPath.toAbsolutePath()),
          () ->
              assertEquals(
                  runs.getFirst().questions().stream()
                      .map(result -> List.of(result.candidates(), result.packed()))
                      .toList(),
                  runs.getLast().questions().stream()
                      .map(result -> List.of(result.candidates(), result.packed()))
                      .toList(),
                  "Fixed corpus and queries should retrieve and pack deterministically"));
    } finally {
      library.stop();
    }
  }

  private static Chunk decode(ObjectMapper mapper, String payload) {
    try {
      return mapper.readValue(payload, Chunk.class);
    } catch (java.io.IOException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static boolean matches(Required required, Chunk chunk, Map<String, String> documentKeys) {
    return required.document().equals(documentKeys.get(chunk.documentId()))
        && required.section().equals(chunk.section())
        && required.texts().stream().allMatch(chunk.text()::contains);
  }

  private static List<Required> missing(
      Question question, List<Chunk> chunks, Map<String, String> documentKeys) {
    return question.required().stream()
        .filter(
            required -> chunks.stream().noneMatch(chunk -> matches(required, chunk, documentKeys)))
        .toList();
  }

  private static Evidence evidence(Chunk chunk, Map<String, String> documentKeys) {
    return new Evidence(
        chunk.id(),
        documentKeys.get(chunk.documentId()),
        chunk.versionId(),
        chunk.section(),
        chunk.startLine(),
        chunk.endLine(),
        chunk.text(),
        chunk.sha256());
  }

  private static Summary summary(List<QuestionResult> outcomes) {
    var answerable =
        outcomes.stream().filter(result -> !result.question().required().isEmpty()).toList();
    var unsupported =
        outcomes.stream().filter(result -> result.question().required().isEmpty()).toList();
    int required =
        answerable.stream().mapToInt(result -> result.question().required().size()).sum();
    int candidateMatches = sum(answerable, QuestionResult::candidateMatches);
    int packedMatches = sum(answerable, QuestionResult::packedMatches);
    var categories = new HashMap<String, CategorySummary>();
    for (var category : List.of("DOCUMENT", "CODE_COMPARISON")) {
      var selected =
          answerable.stream()
              .filter(result -> result.question().category().equals(category))
              .toList();
      int categoryRequired =
          selected.stream().mapToInt(result -> result.question().required().size()).sum();
      categories.put(
          category,
          new CategorySummary(
              selected.size(),
              categoryRequired,
              sum(selected, QuestionResult::candidateMatches) / (double) categoryRequired,
              sum(selected, QuestionResult::packedMatches) / (double) categoryRequired));
    }
    return new Summary(
        outcomes.size(),
        answerable.size(),
        required,
        candidateMatches / (double) required,
        packedMatches / (double) required,
        answerable.stream().filter(result -> result.candidateMissing().isEmpty()).count()
            / (double) answerable.size(),
        answerable.stream().filter(result -> result.packedMissing().isEmpty()).count()
            / (double) answerable.size(),
        unsupported.size(),
        unsupported.stream().filter(result -> !result.candidates().isEmpty()).count(),
        unsupported.stream().filter(result -> !result.packed().isEmpty()).count(),
        percentile95(outcomes.stream().map(QuestionResult::candidateMillis).toList()),
        percentile95(outcomes.stream().map(QuestionResult::packedMillis).toList()),
        categories);
  }

  private static int sum(List<QuestionResult> values, ToIntFunction<QuestionResult> count) {
    return values.stream().mapToInt(count).sum();
  }

  private static double percentile95(List<Double> values) {
    return values.stream().sorted().toList().get((int) Math.ceil(values.size() * 0.95) - 1);
  }

  private static List<DocumentFixture> documents() {
    return List.of(
        doc(
            "transfers",
            "转账业务规范",
            section("个人每日限额", "普通用户每日转账累计不得超过100000元，按付款账户和自然日累计；不按单笔金额计算。"),
            section("企业每日限额", "企业用户每日转账累计上限为1000000元，与普通用户的限额分别配置。"),
            section("新增收款人冷静期", "新增收款人首次转账须等待24小时，冷静期自收款人通过实名校验时开始。"),
            section("转账幂等", "TransferService 以 tenantId 和 requestId 联合作为幂等键，保留24小时；重复请求返回首次转账结果。"),
            section("转账状态", "转账由 CREATED 进入 PROCESSING，再进入 SUCCEEDED 或 FAILED；成功状态不允许回退至处理中。")),
        doc(
            "refunds",
            "退款业务规范",
            section("可退金额", "部分退款可以多次申请，但同一支付累计退款金额不得超过原支付金额，退款不占用转账每日限额。"),
            section("结算后退款", "已结算交易仍可退款，退款款项在申请成功后的第三个工作日到账，记为T+3。"),
            section(
                "退款原因",
                "部分退款必须填写 reasonCode，允许 GOODS_RETURN、DUPLICATE_PAYMENT 和 OTHER；OTHER 还须填写原因说明。"),
            section("退款幂等", "RefundService 使用 refundRequestId 去重并保留7天，重复退款申请返回原退款单号。"),
            section("退款状态", "退款申请从 REQUESTED 进入 REVIEWING，审批通过后进入 REFUNDING，到账后标记 REFUNDED。")),
        doc(
            "identity",
            "身份安全规范",
            section("登录失败锁定", "同一账号连续登录失败5次后锁定30分钟，锁定期间即使密码正确也不得登录。"),
            section(
                "会话有效期", "AuthPolicy 中 accessTokenTtl 为15分钟，refreshTokenTtl 为7天；刷新令牌不能用于直接访问业务接口。"),
            section("高权限认证", "财务管理员执行收款人变更时必须通过MFA双因素认证，普通只读查询无需二次认证。"),
            section("密码要求", "登录密码至少12个字符，须包含大写字母、小写字母和数字，禁止使用最近5次历史密码。"),
            section("服务凭证", "内部服务凭证每90天轮换一次，新旧凭证允许并行使用24小时，轮换事件必须写入审计记录。")),
        doc(
            "notifications",
            "通知投递规范",
            section(
                "支付成功通知",
                "支付成功发布到 transaction.completed 主题；NotificationConsumer 发送业务通知失败时最多重试3次，间隔依次为1分钟、5分钟和30分钟。"),
            section("退款到账通知", "退款到账发布到 refund.finished 主题，携带 refundId 和原支付 paymentId，不复用支付成功主题。"),
            section("短信时间窗口", "营销短信仅在北京时间09:00至20:00发送，交易验证码和支付风险告警不受此窗口限制。"),
            section("投递去重", "通知使用 eventId 和 channel 联合去重，记录保留48小时；同一事件可以分别发送短信和邮件。"),
            section("死信处理", "重试耗尽的通知写入 notification.deadletter，值班人员确认失败原因后才能手动重放。")),
        doc(
            "operations",
            "账务运维手册",
            section("日切时间", "DailyClosingJob 按 Asia/Shanghai 时区在23:00开始日切，23:15前完成；日切期间只暂停账务批量导入。"),
            section("对账周期", "银行流水和内部总账在T+1工作日对账，差异先写入 reconciliation_exception，由财务复核后调整。"),
            section("备份恢复", "账务数据库每15分钟增量备份，恢复点目标RPO为15分钟，恢复时间目标RTO为60分钟。"),
            section("热数据归档", "交易热数据保存365天，之后迁入只读归档库；审计日志适用单独的保留期限。"),
            section("告警升级", "账务批处理连续失败2次时呼叫当班工程师，10分钟未确认则升级给值班负责人。")),
        doc(
            "api",
            "接口契约",
            section(
                "转账接口",
                "TransferController 通过 POST /api/transfers 创建转账，必填字段为 payerId、payeeId、amount 和 requestId。"),
            section(
                "超限错误", "转账超过每日限额时返回 HTTP 422 和 LIMIT_EXCEEDED；账户冻结返回 HTTP 409 和 ACCOUNT_FROZEN。"),
            section(
                "退款接口",
                "POST /api/refunds 接收 paymentId、refundAmount 和 refundRequestId，退款查询使用 GET /api/refunds/{refundId}。"),
            section("接口限流", "转账创建接口每租户每分钟最多60次请求，退款申请接口每租户每分钟最多30次，超过后返回 HTTP 429。"),
            section(
                "分页契约", "GET /api/transfers 使用 cursor 分页，默认每页20条，最大100条；返回 nextCursor 为空表示末页。")),
        doc(
            "ledger",
            "账务数据字典",
            section(
                "金额存储",
                "ledger_entry.amount_cents 使用 BIGINT 整数分存储，Java LedgerEntry 不得以浮点数表示金额；币种写入 currency_code。"),
            section("借贷平衡", "同一 journal_id 下 debit_cents 合计必须等于 credit_cents 合计，不平衡的分录禁止入账。"),
            section(
                "请求唯一约束",
                "transfer_order 在 tenant_id 和 request_id 上建立联合唯一约束，不同租户可以使用相同 request_id。"),
            section("账务删除规则", "已入账 ledger_entry 不允许物理删除；更正必须创建反向分录并通过 reversal_of 关联原分录。"),
            section("版本锁", "账户余额 balance_account.version 用于乐观锁，并发冲突须重新读取余额后最多重试2次。")),
        doc(
            "audit",
            "审计合规规范",
            section("账号脱敏", "AuditExporter 导出收付款账号时仅保留末4位，前面字符全部替换为星号；姓名保留首字。"),
            section("审计保留", "交易操作审计日志保留7年，禁止由项目运维人员单独清理；热数据归档不改变该期限。"),
            section("导出审批", "完整交易审计报表导出需要两名不同管理员批准，批准后下载链接仅有效30分钟。"),
            section("日志禁记字段", "任何应用日志均不得记录明文 password、accessToken 或 refreshToken，排障时也不能临时开启这些字段。"),
            section("角色权限", "SUPPORT 角色只允许查看脱敏交易；FINANCE_OPERATOR 可以发起退款，但不得审批本人发起的退款。")));
  }

  private static List<Question> questions() {
    return List.of(
        question(
            "d01",
            "DOCUMENT",
            "普通用户每日转账限额是多少，按单笔还是按累计计算？",
            required("transfers", "个人每日限额", "按付款账户和自然日累计")),
        question(
            "d02", "DOCUMENT", "公司账户一天最多能转出多少金额？", required("transfers", "企业每日限额", "1000000元")),
        question(
            "d03",
            "DOCUMENT",
            "刚添加的收款人什么时候才能发起第一笔转账？",
            required("transfers", "新增收款人冷静期", "等待24小时")),
        question(
            "d04",
            "DOCUMENT",
            "一笔支付分多次退款，累计可退金额有什么限制？",
            required("refunds", "可退金额", "累计退款金额不得超过原支付金额")),
        question(
            "d05", "DOCUMENT", "已经结算的交易退款后需要多久才能到账？", required("refunds", "结算后退款", "第三个工作日到账")),
        question(
            "d06",
            "DOCUMENT",
            "部分退款的 reasonCode 填 OTHER 时还要补什么？",
            required("refunds", "退款原因", "OTHER 还须填写原因说明")),
        question(
            "d07",
            "DOCUMENT",
            "账号连续输错五次密码会锁多久，锁定时输对能否进入？",
            required("identity", "登录失败锁定", "锁定期间即使密码正确也不得登录")),
        question(
            "d08",
            "DOCUMENT",
            "访问令牌和刷新令牌分别多长时间过期？",
            required("identity", "会话有效期", "accessTokenTtl 为15分钟，refreshTokenTtl 为7天")),
        question(
            "d09",
            "DOCUMENT",
            "财务管理员修改收款人是否要做双因素认证？",
            required("identity", "高权限认证", "必须通过MFA双因素认证")),
        question(
            "d10",
            "DOCUMENT",
            "支付成功通知投递失败会重试几次，间隔多长？",
            required("notifications", "支付成功通知", "间隔依次为1分钟、5分钟和30分钟")),
        question(
            "d11",
            "DOCUMENT",
            "退款到账事件发送到哪个主题，关联支付用哪个字段？",
            required("notifications", "退款到账通知", "携带 refundId 和原支付 paymentId")),
        question(
            "d12",
            "DOCUMENT",
            "夜间能发营销短信吗，交易验证码是否也被时间窗口限制？",
            required("notifications", "短信时间窗口", "交易验证码和支付风险告警不受此窗口限制")),
        question(
            "d13",
            "DOCUMENT",
            "日切几点开始，使用哪个时区，期间暂停什么操作？",
            required("operations", "日切时间", "Asia/Shanghai 时区在23:00开始日切")),
        question(
            "d14",
            "DOCUMENT",
            "银行流水与总账何时对账，发现差异该交给谁处理？",
            required("operations", "对账周期", "由财务复核后调整")),
        question(
            "d15",
            "DOCUMENT",
            "数据库灾难恢复允许丢失多久数据，恢复服务目标多久？",
            required("operations", "备份恢复", "RPO为15分钟，恢复时间目标RTO为60分钟")),
        question(
            "d16",
            "DOCUMENT",
            "创建转账使用什么 HTTP 方法和路径，哪些参数必须提交？",
            required("api", "转账接口", "必填字段为 payerId、payeeId、amount 和 requestId")),
        question(
            "d17",
            "DOCUMENT",
            "转账超限与账户冻结各返回什么状态码和业务错误？",
            required("api", "超限错误", "HTTP 422 和 LIMIT_EXCEEDED", "HTTP 409 和 ACCOUNT_FROZEN")),
        question(
            "d18",
            "DOCUMENT",
            "转账和退款每租户每分钟分别能调用多少次？",
            required("api", "接口限流", "转账创建接口每租户每分钟最多60次请求", "退款申请接口每租户每分钟最多30次")),
        question(
            "d19",
            "DOCUMENT",
            "ledger_entry.amount_cents 用什么数据库类型和货币单位？",
            required("ledger", "金额存储", "BIGINT 整数分存储")),
        question(
            "d20",
            "DOCUMENT",
            "同一个 journal_id 的借贷分录满足什么条件才能入账？",
            required("ledger", "借贷平衡", "debit_cents 合计必须等于 credit_cents 合计")),
        question(
            "d21",
            "DOCUMENT",
            "账务分录入账后能直接删掉吗，纠错应怎样关联原记录？",
            required("ledger", "账务删除规则", "通过 reversal_of 关联原分录")),
        question("d22", "DOCUMENT", "导出报表时收付款账号和姓名应如何脱敏？", required("audit", "账号脱敏", "仅保留末4位")),
        question(
            "d23",
            "DOCUMENT",
            "审计操作日志要留几年，交易热数据归档会改变期限吗？",
            required("audit", "审计保留", "热数据归档不改变该期限")),
        question(
            "d24",
            "DOCUMENT",
            "完整交易审计报表需要几人批准，下载链接有效多久？",
            required("audit", "导出审批", "两名不同管理员批准", "下载链接仅有效30分钟")),
        question(
            "c01",
            "CODE_COMPARISON",
            "检查 src/main/java/payment/TransferService.java 中 requestId 去重键和过期时间是否符合资料规定。",
            required("transfers", "转账幂等", "tenantId 和 requestId 联合作为幂等键，保留24小时")),
        question(
            "c02",
            "CODE_COMPARISON",
            "对照 RefundService 的 refundRequestId 实现，退款去重记录应保留几天？",
            required("refunds", "退款幂等", "refundRequestId 去重并保留7天")),
        question(
            "c03",
            "CODE_COMPARISON",
            "检查 config/AuthPolicy.java 的 accessTokenTtl 和 refreshTokenTtl 配置是否满足会话规范。",
            required("identity", "会话有效期", "accessTokenTtl 为15分钟，refreshTokenTtl 为7天")),
        question(
            "c04",
            "CODE_COMPARISON",
            "检查 NotificationConsumer 对 transaction.completed 的重试次数和间隔是否正确。",
            required("notifications", "支付成功通知", "最多重试3次，间隔依次为1分钟、5分钟和30分钟")),
        question(
            "c05",
            "CODE_COMPARISON",
            "对照运维规范检查 jobs/DailyClosingJob.java 的触发时刻、时区和导入暂停范围。",
            required("operations", "日切时间", "日切期间只暂停账务批量导入")),
        question(
            "c06",
            "CODE_COMPARISON",
            "检查 TransferController 中 POST /api/transfers 的必填参数，并核对超限返回 LIMIT_EXCEEDED 的 HTTP 状态。",
            required("api", "转账接口", "必填字段为 payerId、payeeId、amount 和 requestId"),
            required("api", "超限错误", "HTTP 422 和 LIMIT_EXCEEDED")),
        question(
            "c07",
            "CODE_COMPARISON",
            "检查 LedgerEntry 的金额类型以及 journal_id 借贷平衡验证是否符合数据字典。",
            required("ledger", "金额存储", "Java LedgerEntry 不得以浮点数表示金额"),
            required("ledger", "借贷平衡", "不平衡的分录禁止入账")),
        question(
            "c08",
            "CODE_COMPARISON",
            "检查 AuditExporter 的账号脱敏和导出审批人数是否达到审计要求。",
            required("audit", "账号脱敏", "仅保留末4位"),
            required("audit", "导出审批", "两名不同管理员批准")),
        question("u01", "UNANSWERABLE", "企业用户转账每月累计总额度是多少？"),
        question("u02", "UNANSWERABLE", "跨境转账按哪一天的外汇牌价结算？"),
        question("u03", "UNANSWERABLE", "退款申请需要向用户收多少手续费？"),
        question("u04", "UNANSWERABLE", "未成年人登录是否必须监护人授权？"),
        question("u05", "UNANSWERABLE", "银行对账文件采用哪种加密算法？"),
        question("u06", "UNANSWERABLE", "生产环境 Kubernetes 有多少个工作节点？"),
        question("u07", "UNANSWERABLE", "API 网关熔断器的失败比例阈值是多少？"),
        question("u08", "UNANSWERABLE", "电子发票的税率和开票抬头校验规则是什么？"));
  }

  private static DocumentFixture doc(String key, String title, Section... sections) {
    return new DocumentFixture(key, title, List.of(sections));
  }

  private static Section section(String title, String text) {
    return new Section(title, text);
  }

  private static Required required(String document, String section, String... texts) {
    return new Required(document, section, List.of(texts));
  }

  private static Question question(String id, String category, String query, Required... required) {
    return new Question(id, category, query, List.of(required));
  }

  private record Section(String title, String text) {}

  private record DocumentFixture(String key, String title, List<Section> sections) {
    String markdown() {
      var out = new StringBuilder("# " + title + "\n");
      sections.forEach(
          section ->
              out.append("## ")
                  .append(section.title())
                  .append('\n')
                  .append(section.text())
                  .append('\n'));
      return out.toString();
    }
  }

  private record Required(String document, String section, List<String> texts) {}

  private record Question(String id, String category, String query, List<Required> required) {}

  private record Evidence(
      String chunkId,
      String document,
      String version,
      String section,
      int startLine,
      int endLine,
      String text,
      String sha256) {}

  private record QuestionResult(
      Question question,
      int candidateMatches,
      int packedMatches,
      List<Required> candidateMissing,
      List<Required> packedMissing,
      double candidateMillis,
      double packedMillis,
      List<Evidence> candidates,
      List<Evidence> packed,
      int packedEstimatedTokens,
      List<String> omissions,
      String snapshotDigest) {}

  private record CategorySummary(
      int questions, int requiredFragments, double recallAt8, double packedRecall) {}

  private record Summary(
      int questions,
      int answerableQuestions,
      int requiredFragments,
      double recallAt8,
      double packedRecall,
      double completeCandidateQuestionRate,
      double completePackedQuestionRate,
      int unsupportedQuestions,
      long unsupportedWithCandidates,
      long unsupportedWithPackedEvidence,
      double smallCorpusCandidateP95Millis,
      double smallCorpusEndToEndSnapshotP95Millis,
      Map<String, CategorySummary> categories) {}

  private record RunResult(int repetition, Summary summary, List<QuestionResult> questions) {}

  private record EvaluationReport(
      String datasetVersion,
      Instant generatedAt,
      String scope,
      String methodology,
      int corpusChunks,
      int candidateLimit,
      int tokenBudget,
      double minimumRecallAt8,
      double minimumPackedRecall,
      List<DocumentFixture> documents,
      List<Question> questions,
      List<RunResult> runs,
      Summary summary) {}
}
