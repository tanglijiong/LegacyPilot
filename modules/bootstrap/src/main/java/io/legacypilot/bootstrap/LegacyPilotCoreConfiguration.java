package io.legacypilot.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.legacypilot.analysis.java.JavaProjectIndexer;
import io.legacypilot.application.port.IdGenerator;
import io.legacypilot.application.port.ProjectRepository;
import io.legacypilot.application.port.SourceFileReader;
import io.legacypilot.application.port.TaskRepository;
import io.legacypilot.application.port.TaskRunRepository;
import io.legacypilot.application.port.WorkspaceService;
import io.legacypilot.application.service.CancelRunUseCase;
import io.legacypilot.application.service.CreateTaskUseCase;
import io.legacypilot.application.service.GetProjectUseCase;
import io.legacypilot.application.service.GetRunStatusUseCase;
import io.legacypilot.application.service.GetTaskUseCase;
import io.legacypilot.application.service.InspectProjectUseCase;
import io.legacypilot.application.service.ListProjectTasksUseCase;
import io.legacypilot.application.service.ListProjectsUseCase;
import io.legacypilot.application.service.ReadProjectSourceUseCase;
import io.legacypilot.application.service.RegisterProjectUseCase;
import io.legacypilot.application.service.RemoveProjectUseCase;
import io.legacypilot.application.service.StartRunUseCase;
import io.legacypilot.context.ContextBuilder;
import io.legacypilot.context.ContextCompactor;
import io.legacypilot.context.HybridRetriever;
import io.legacypilot.context.Retriever;
import io.legacypilot.context.TaskMemoryStore;
import io.legacypilot.context.TokenEstimator;
import io.legacypilot.model.ModelCostTable;
import io.legacypilot.model.ModelErrorType;
import io.legacypilot.model.ModelException;
import io.legacypilot.model.RawModelClient;
import io.legacypilot.model.StructuredModelGateway;
import io.legacypilot.model.springai.LocalHttpRawModelClient;
import io.legacypilot.model.springai.SpringAiRawModelClient;
import io.legacypilot.model.springai.UnixSocketRawModelClient;
import io.legacypilot.observability.AgentMetrics;
import io.legacypilot.observability.FileReportStore;
import io.legacypilot.observability.FileTraceSink;
import io.legacypilot.observability.ReportStore;
import io.legacypilot.observability.SensitiveDataRedactor;
import io.legacypilot.observability.TraceSink;
import io.legacypilot.persistence.JdbcProjectRepository;
import io.legacypilot.persistence.JdbcRunExecutionCommandRepository;
import io.legacypilot.persistence.JdbcTaskRepository;
import io.legacypilot.persistence.JdbcTaskRunRepository;
import io.legacypilot.runtime.ActionJournal;
import io.legacypilot.runtime.AgentPlanner;
import io.legacypilot.runtime.AgentRunRequestStore;
import io.legacypilot.runtime.AgentRuntime;
import io.legacypilot.runtime.ApprovalStore;
import io.legacypilot.runtime.CapabilityGrantStore;
import io.legacypilot.runtime.CapabilityService;
import io.legacypilot.runtime.CheckpointStore;
import io.legacypilot.runtime.FileActionJournal;
import io.legacypilot.runtime.FileAgentRunRequestStore;
import io.legacypilot.runtime.FileApprovalStore;
import io.legacypilot.runtime.FileCapabilityGrantStore;
import io.legacypilot.runtime.FileCheckpointStore;
import io.legacypilot.runtime.FileRunLeaseStore;
import io.legacypilot.runtime.FileTaskMemoryStore;
import io.legacypilot.runtime.RecoveryCoordinator;
import io.legacypilot.runtime.RunLeaseStore;
import io.legacypilot.sandbox.DockerImagePolicy;
import io.legacypilot.sandbox.DockerSandbox;
import io.legacypilot.sandbox.SandboxExecutor;
import io.legacypilot.sandbox.SandboxLimits;
import io.legacypilot.tool.filesystem.ApplyPatchTool;
import io.legacypilot.tool.filesystem.CreatePatchTool;
import io.legacypilot.tool.filesystem.ReadFileTool;
import io.legacypilot.tool.filesystem.SearchCodeTool;
import io.legacypilot.tool.git.GitDiffTool;
import io.legacypilot.tool.maven.MavenTool;
import io.legacypilot.tool.spi.AgentTool;
import io.legacypilot.tool.spi.DefaultExecutionPolicy;
import io.legacypilot.tool.spi.ExecutionPolicy;
import io.legacypilot.tool.spi.PolicyLoader;
import io.legacypilot.tool.spi.ToolExecutor;
import io.legacypilot.tool.spi.ToolRegistry;
import io.legacypilot.verification.DiffPolicyCheck;
import io.legacypilot.verification.ToolVerificationCheck;
import io.legacypilot.verification.VerificationPipeline;
import io.legacypilot.verification.WorkspaceIntegrityCheck;
import io.legacypilot.workspace.GitSourceFileReader;
import io.legacypilot.workspace.GitWorkspaceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
public class LegacyPilotCoreConfiguration {

  @Bean
  Clock legacyPilotClock() {
    return Clock.systemUTC();
  }

  @Bean
  IdGenerator legacyPilotIdGenerator() {
    return prefix -> prefix + "-" + UUID.randomUUID();
  }

  @Bean
  JdbcClient legacyPilotJdbcClient(DataSource dataSource) {
    return JdbcClient.create(dataSource);
  }

  @Bean
  ProjectRepository projectRepository(JdbcClient jdbc, DataSource dataSource) {
    return new JdbcProjectRepository(
        jdbc,
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)));
  }

  @Bean
  io.legacypilot.persistence.JdbcConversationRepository conversationRepository(
      JdbcClient jdbc, ObjectMapper mapper, DataSource dataSource, Clock clock) {
    return new io.legacypilot.persistence.JdbcConversationRepository(
        jdbc,
        mapper,
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)),
        clock);
  }

  @Bean
  io.legacypilot.application.port.ProjectMemoryRepository projectMemoryRepository(
      JdbcClient jdbc, ObjectMapper mapper, DataSource dataSource, Clock clock) {
    return new io.legacypilot.persistence.JdbcProjectMemoryRepository(
        jdbc,
        mapper,
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)),
        clock);
  }

  @Bean
  TaskRepository taskRepository(JdbcClient jdbc) {
    return new JdbcTaskRepository(jdbc);
  }

  @Bean
  TaskRunRepository taskRunRepository(JdbcClient jdbc) {
    return new JdbcTaskRunRepository(jdbc);
  }

  @Bean
  io.legacypilot.application.port.RunExecutionCommandRepository runExecutionCommandRepository(
      JdbcClient jdbc) {
    return new JdbcRunExecutionCommandRepository(jdbc);
  }

  @Bean
  WorkspaceService workspaceService(
      @Value("${legacy-pilot.workspace.root:${user.dir}/.legacy-pilot}") Path root,
      @Value("${legacy-pilot.workspace.command-timeout:30s}") Duration timeout,
      @Value("${legacy-pilot.workspace.max-output-characters:65536}") int maxOutputCharacters) {
    return new GitWorkspaceService(root, timeout, maxOutputCharacters);
  }

  @Bean
  SourceFileReader sourceFileReader(
      @Value("${legacy-pilot.source.max-file-bytes:1048576}") long maxFileBytes,
      @Value("${legacy-pilot.workspace.command-timeout:30s}") Duration timeout,
      WorkspaceService workspaces) {
    return new GitSourceFileReader(maxFileBytes, timeout).withWorkspaces(workspaces);
  }

  @Bean
  RegisterProjectUseCase registerProjectUseCase(
      ProjectRepository projects, WorkspaceService workspaces, IdGenerator ids, Clock clock) {
    return new RegisterProjectUseCase(projects, workspaces, ids, clock);
  }

  @Bean
  InspectProjectUseCase inspectProjectUseCase(WorkspaceService workspaces) {
    return new InspectProjectUseCase(workspaces);
  }

  @Bean
  GetProjectUseCase getProjectUseCase(ProjectRepository projects) {
    return new GetProjectUseCase(projects);
  }

  @Bean
  ReadProjectSourceUseCase readProjectSourceUseCase(
      ProjectRepository projects, SourceFileReader sourceFiles) {
    return new ReadProjectSourceUseCase(projects, sourceFiles);
  }

  @Bean
  ListProjectsUseCase listProjectsUseCase(ProjectRepository projects) {
    return new ListProjectsUseCase(projects);
  }

  @Bean
  RemoveProjectUseCase removeProjectUseCase(ProjectRepository projects) {
    return new RemoveProjectUseCase(projects);
  }

  @Bean
  CreateTaskUseCase createTaskUseCase(
      ProjectRepository projects,
      TaskRepository tasks,
      IdGenerator ids,
      Clock clock,
      io.legacypilot.persistence.JdbcConversationRepository conversations) {
    return new CreateTaskUseCase(projects, tasks, ids, clock).withConversations(conversations);
  }

  @Bean
  GetTaskUseCase getTaskUseCase(TaskRepository tasks) {
    return new GetTaskUseCase(tasks);
  }

  @Bean
  ListProjectTasksUseCase listProjectTasksUseCase(
      ProjectRepository projects, TaskRepository tasks) {
    return new ListProjectTasksUseCase(projects, tasks);
  }

  @Bean
  StartRunUseCase startRunUseCase(
      ProjectRepository projects,
      TaskRepository tasks,
      TaskRunRepository runs,
      WorkspaceService workspaces,
      IdGenerator ids,
      Clock clock,
      io.legacypilot.persistence.JdbcConversationRepository conversations) {
    return new StartRunUseCase(projects, tasks, runs, workspaces, ids, clock)
        .withConversations(conversations);
  }

  @Bean
  GetRunStatusUseCase getRunStatusUseCase(TaskRunRepository runs) {
    return new GetRunStatusUseCase(runs);
  }

  @Bean
  CancelRunUseCase cancelRunUseCase(
      ProjectRepository projects,
      TaskRepository tasks,
      TaskRunRepository runs,
      WorkspaceService workspaces,
      Clock clock) {
    return new CancelRunUseCase(projects, tasks, runs, workspaces, clock);
  }

  @Bean
  SandboxExecutor sandboxExecutor(
      @Value("${legacy-pilot.sandbox.maven-image:" + DockerSandbox.DEFAULT_MAVEN_IMAGE + "}")
          String mavenImage,
      @Value("${legacy-pilot.sandbox.digest-required:false}") boolean digestRequired) {
    var imagePolicy =
        digestRequired
            ? DockerImagePolicy.digestPinned(Set.of(mavenImage))
            : DockerImagePolicy.allowlisted(Set.of(mavenImage));
    return new DockerSandbox(
        "docker", imagePolicy, Set.of("mvn"), Set.of("MAVEN_OPTS", "JAVA_TOOL_OPTIONS"), false);
  }

  @Bean
  JavaProjectIndexer javaProjectIndexer() {
    return new JavaProjectIndexer();
  }

  @Bean
  Retriever codeRetriever() {
    return HybridRetriever.defaults();
  }

  @Bean
  ContextBuilder contextBuilder(Retriever retriever) {
    return new ContextBuilder(retriever, TokenEstimator.conservative());
  }

  @Bean
  ReadFileTool readFileTool() {
    return new ReadFileTool();
  }

  @Bean
  SearchCodeTool searchCodeTool() {
    return new SearchCodeTool();
  }

  @Bean
  AgentTool findReferencesTool() {
    return SearchCodeTool.findReferences();
  }

  @Bean
  CreatePatchTool createPatchTool() {
    return new CreatePatchTool();
  }

  @Bean
  ApplyPatchTool applyPatchTool(
      @Value("${legacy-pilot.tools.writable-globs:src/**,pom.xml}") List<String> writableGlobs,
      @Value("${legacy-pilot.tools.direct-writable-globs:**}") List<String> directWritableGlobs) {
    return new ApplyPatchTool(writableGlobs, directWritableGlobs);
  }

  @Bean
  GitDiffTool gitDiffTool() {
    return new GitDiffTool();
  }

  @Bean
  SandboxLimits sandboxLimits() {
    return SandboxLimits.safeDefaults();
  }

  @Bean
  MavenTool compileProjectTool(
      SandboxExecutor sandbox,
      SandboxLimits limits,
      @Value("${legacy-pilot.maven.cache:${user.home}/.m2/repository}") Path cache,
      @Value("${legacy-pilot.sandbox.maven-image:" + DockerSandbox.DEFAULT_MAVEN_IMAGE + "}")
          String image) {
    return MavenTool.compile(sandbox, cache, Set.of(), mavenProperties(), limits, image);
  }

  @Bean
  MavenTool runTestsTool(
      SandboxExecutor sandbox,
      SandboxLimits limits,
      @Value("${legacy-pilot.maven.cache:${user.home}/.m2/repository}") Path cache,
      @Value("${legacy-pilot.sandbox.maven-image:" + DockerSandbox.DEFAULT_MAVEN_IMAGE + "}")
          String image) {
    return MavenTool.tests(sandbox, cache, Set.of(), mavenProperties(), limits, image);
  }

  @Bean
  MavenTool runTestClassTool(
      SandboxExecutor sandbox,
      SandboxLimits limits,
      @Value("${legacy-pilot.maven.cache:${user.home}/.m2/repository}") Path cache,
      @Value("${legacy-pilot.sandbox.maven-image:" + DockerSandbox.DEFAULT_MAVEN_IMAGE + "}")
          String image) {
    return MavenTool.testClass(sandbox, cache, Set.of(), mavenProperties(), limits, image);
  }

  @Bean
  MavenTool staticAnalysisTool(
      SandboxExecutor sandbox,
      SandboxLimits limits,
      @Value("${legacy-pilot.maven.cache:${user.home}/.m2/repository}") Path cache,
      @Value("${legacy-pilot.sandbox.maven-image:" + DockerSandbox.DEFAULT_MAVEN_IMAGE + "}")
          String image) {
    return MavenTool.staticAnalysis(sandbox, cache, Set.of(), mavenProperties(), limits, image);
  }

  @Bean
  ToolRegistry toolRegistry(List<AgentTool> tools) {
    return new ToolRegistry(tools);
  }

  @Bean
  ExecutionPolicy executionPolicy(@Value("${legacy-pilot.policy.file:}") String policyFile) {
    if (policyFile.isBlank()) {
      return new DefaultExecutionPolicy();
    }
    var loader = new PolicyLoader(PolicyLoader.secureDefault());
    loader.reload(Path.of(policyFile));
    return loader;
  }

  @Bean
  ToolExecutor toolExecutor(
      ToolRegistry registry, ExecutionPolicy executionPolicy, ObjectMapper mapper) {
    return new ToolExecutor(registry, executionPolicy, mapper);
  }

  @Bean
  RawModelClient rawModelClient(
      ObjectProvider<ChatModel> chatModel,
      ObjectMapper mapper,
      @Value("${legacy-pilot.model.unix-socket:}") String unixSocket,
      @Value("${legacy-pilot.model.base-url:}") String baseUrl) {
    if (!unixSocket.isBlank() && !baseUrl.isBlank()) {
      throw new IllegalArgumentException("configure only one local model endpoint");
    }
    if (!unixSocket.isBlank()) {
      return new UnixSocketRawModelClient(Path.of(unixSocket), mapper);
    }
    if (!baseUrl.isBlank()) {
      return new LocalHttpRawModelClient(baseUrl, mapper);
    }
    var provider = chatModel.getIfAvailable();
    if (provider == null) {
      return request -> {
        throw new ModelException(
            ModelErrorType.PROVIDER_UNAVAILABLE, "No Spring AI ChatModel is configured", false);
      };
    }
    return new SpringAiRawModelClient(provider, new ModelCostTable(java.util.Map.of()));
  }

  @Bean
  StructuredModelGateway modelGateway(
      RawModelClient client,
      ObjectMapper mapper,
      @Value("${legacy-pilot.model.maximum-corrections:2}") int maximumCorrections) {
    return new StructuredModelGateway(client, mapper, maximumCorrections);
  }

  @Bean
  AgentPlanner agentPlanner(
      StructuredModelGateway models, ObjectMapper mapper, ToolRegistry registry) {
    return new AgentPlanner(models, mapper, registry.descriptors());
  }

  @Bean
  CheckpointStore checkpointStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileCheckpointStore(stateRoot.resolve("checkpoints"), mapper);
  }

  @Bean
  ApprovalStore approvalStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileApprovalStore(stateRoot.resolve("approvals.json"), mapper);
  }

  @Bean
  CapabilityGrantStore capabilityGrantStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileCapabilityGrantStore(stateRoot.resolve("capabilities.json"), mapper);
  }

  @Bean
  CapabilityService capabilityService(
      CapabilityGrantStore capabilities, TraceSink trace, Clock clock) {
    return new CapabilityService(capabilities, trace, clock);
  }

  @Bean
  AgentRunRequestStore agentRunRequestStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileAgentRunRequestStore(stateRoot.resolve("requests"), mapper);
  }

  @Bean
  TraceSink traceSink(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileTraceSink(stateRoot.resolve("traces"), mapper, new SensitiveDataRedactor(8_192));
  }

  @Bean
  ActionJournal actionJournal(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileActionJournal(stateRoot.resolve("actions"), mapper);
  }

  @Bean
  RunLeaseStore runLeaseStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileRunLeaseStore(stateRoot.resolve("leases"), mapper);
  }

  @Bean
  TaskMemoryStore taskMemoryStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper,
      @Value("${legacy-pilot.agent.memory.maximum-entries:5000}") int maximumEntries) {
    return new FileTaskMemoryStore(stateRoot.resolve("memory"), mapper, maximumEntries);
  }

  @Bean
  ContextCompactor contextCompactor() {
    return new ContextCompactor(TokenEstimator.conservative());
  }

  @Bean
  ReportStore reportStore(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper) {
    return new FileReportStore(stateRoot.resolve("reports"), mapper);
  }

  @Bean
  AgentMetrics agentMetrics() {
    return new AgentMetrics(new SimpleMeterRegistry());
  }

  @Bean
  VerificationPipeline verificationPipeline(
      ObjectMapper mapper,
      @Value("${legacy-pilot.verification.maximum-changed-lines:2000}") int maximumChangedLines,
      @Value("${legacy-pilot.verification.static-analysis-required:false}")
          boolean staticAnalysisRequired,
      @Value("${legacy-pilot.verification.protected-globs:.git/**,.github/**}")
          List<String> protectedGlobs) {
    var empty = mapper.createObjectNode();
    return new VerificationPipeline(
        List.of(
            new WorkspaceIntegrityCheck(),
            new DiffPolicyCheck(maximumChangedLines, protectedGlobs),
            new ToolVerificationCheck("compile", "compile_project", empty, true, true),
            new ToolVerificationCheck("tests", "run_tests", empty, true, true),
            new ToolVerificationCheck(
                "static-analysis", "static_analysis", empty, staticAnalysisRequired, true)));
  }

  @Bean
  AgentRuntime agentRuntime(
      AgentPlanner planner,
      ContextBuilder contexts,
      ToolExecutor tools,
      VerificationPipeline verification,
      CheckpointStore checkpoints,
      AgentRunRequestStore requests,
      ApprovalStore approvals,
      TraceSink trace,
      ReportStore reports,
      AgentMetrics metrics,
      ObjectMapper mapper,
      Clock clock,
      ActionJournal journal,
      RunLeaseStore leases,
      TaskMemoryStore memories,
      ContextCompactor compactor,
      @Value("${legacy-pilot.agent.owner:}") String owner,
      @Value("${legacy-pilot.agent.lease-ttl:2m}") Duration leaseTtl) {
    return new AgentRuntime(
        planner,
        contexts,
        tools,
        verification,
        checkpoints,
        requests,
        approvals,
        trace,
        reports,
        metrics,
        mapper,
        clock,
        journal,
        leases,
        memories,
        compactor,
        owner.isBlank() ? "runtime-" + UUID.randomUUID() : owner,
        leaseTtl);
  }

  @Bean
  RecoveryCoordinator recoveryCoordinator(
      @Value("${legacy-pilot.agent.state-root:${user.dir}/.legacy-pilot/agent}") Path stateRoot,
      ObjectMapper mapper,
      AgentRuntime runtime) {
    return new RecoveryCoordinator(
        new FileCheckpointStore(stateRoot.resolve("checkpoints"), mapper), runtime);
  }

  private static Set<String> mavenProperties() {
    return Set.of("skipTests", "maven.test.failure.ignore");
  }
}
