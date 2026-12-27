# MCP 接入验收复现

本目录使用官方 Python MCP SDK，启动实际 LegacyPilot MCP JAR 并连接真实 REST 服务，验证工具连通和证据一致性。当前固定 SDK 为 2.3.0，测试连接项目的 `auto` 协商回退和显式 `legacy`，另测原本地目录 `auto` 兼容；本服务实现 `2025-06-18` tools 子集。

## 准备

```bash
./mvnw verify
python3 -m venv /absolute/path/to/mcp-test-venv
/absolute/path/to/mcp-test-venv/bin/pip install -r scripts/mcp-acceptance/requirements.txt
```

完整 Java 验证也会生成 DOCX/PDF 样本：`apps/server/target/library-format-fixtures`。不要使用生产服务或生产数据目录。可以用下面的命令单独启动回环 demo REST 服务，当前读取验收不需要模型或 Docker：

```bash
mcp_runtime_root=/absolute/path/to/isolated-mcp-runtime
mkdir -p "$mcp_runtime_root"
./deploy/demo/prepare-banking-fixture.sh "$mcp_runtime_root/banking-demo"
SERVER_PORT=18084 SPRING_PROFILES_ACTIVE=demo \
  LEGACY_PILOT_DEMO_SOURCE="$mcp_runtime_root/banking-demo" \
  LEGACY_PILOT_DATA_DIR="$mcp_runtime_root/data" \
  LEGACY_PILOT_WORK_ROOT="$mcp_runtime_root/work" \
  LEGACY_PILOT_AGENT_STATE_ROOT="$mcp_runtime_root/agent" \
  java -jar apps/server/target/legacy-pilot-server-0.3.0-SNAPSHOT.jar
```

服务地址为 `http://127.0.0.1:18084`，`/api/v1/demo/session` 就绪后可运行下一节。`$mcp_runtime_root/agent` 需作为驱动的 `--agent-state-root`，服务结束时在运行它的终端停止。完整 Web/Agent 演示仍见 [本地演示指南](../../deploy/demo/README.md)，其预检还包含模型及 Docker。

## 实际 SDK / JAR / 服务验收

```bash
/absolute/path/to/mcp-test-venv/bin/python scripts/mcp-acceptance/smoke.py \
  --base http://127.0.0.1:18084/api/v1 \
  --jar modules/java-project-mcp/target/legacy-pilot-java-project-mcp-0.3.0-SNAPSHOT.jar \
  --agent-state-root /absolute/path/to/isolated-service/agent \
  --output /absolute/path/to/mcp-acceptance-output
```

驱动取得仅限本地 demo 的临时开发者身份，只在内存中持有令牌并通过子进程环境传给 MCP JAR。结果不记录令牌。每次新建合成工程、项目和资料，测试包括：

- 两种 SDK 模式初始化、ping、七项工具发现，所有新增工具只读。
- 资料规范与源码分别取证；确切文档版本与源码 revision 读取，内容哈希一致。
- 工作目录变化后，已返回的 revision 仍读取固定快照。
- Word 段落和 PDF 页号、解析警告可经 MCP 返回。
- 跨项目文档 ID、额外 projectId 参数和错误 revision 被拒绝。
- 更新后仍可明确读取旧资料版本；停用及项目整体关闭生效。
- 已有验证结果的工具传输及字段过滤。

验证报告使用驱动明确写入隔离 state root 的合成 `CREATED / NOT_RUN` 报告，测试读回与过滤，不代表实际运行了 Maven 或模型。正向/反向报告归属另由 `ProjectMcpApiTest` 验证。驱动不请求模型、不执行任务、不发出审批或修改真实工程；只会变更自己的合成目录和资料。

`--output` 保存原始 SDK 结果 `sdk-smoke.json` 以及合成源码；结果包含 JAR SHA256 与 SDK 版本。服务中创建的测试记录留在临时数据目录；关闭测试服务并按需保留证据后清理该目录。`--agent-state-root` 必须是当前隔离服务的实际目录，不能传生产路径。

## 专项回归

```bash
./mvnw -pl modules/java-project-mcp -am test \
  -Dtest=McpServerTest,McpProtocolTest,ConnectedProjectToolsTest,McpProjectClientDeadlineTest \
  -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -pl apps/server -am test \
  -Dtest=ProjectMcpApiTest,ProjectLibraryReadApiTest,ProjectLibraryApiTest,ProjectLibraryServiceTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

覆盖原有工具、JSON-RPC 与通知、响应上限、超时/中断、重定向、鉴权和服务异常、跨项目范围、资料版本与停用、只读表行数、源码审计及验证结果过滤。完整 `verify` 继续执行既有静态与覆盖率门槛；不降低原 80% 行覆盖率要求。

实施说明见 [MCP Server](../../docs/MCP_SERVER.md)，本次结果见 [2026-10-28 验收记录](../../docs/evidence/mcp/2026-10-28/README.md)。这不是客户端模型质量评测，不把协议和证据读取成功解释为联合判断正确或自动修改可靠。
