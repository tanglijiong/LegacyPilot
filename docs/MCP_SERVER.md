# MCP Server：源码、项目资料与验证

LegacyPilot 提供本地 STDIO MCP Server，支持两种独立模式。2026-10-28 新增“连接项目”模式，让外部支持 MCP 的 AI 客户端使用工作台已维护的项目资料与源码证据。实施范围见 [功能计划](MCP_SERVER_PLAN.md)。

| 模式 | 绑定对象 | 能力 |
| --- | --- | --- |
| 本地工作目录（原有） | 启动时指定的单一 workspace | 搜索、读取、引用查找、受授权补丁、Git diff、Maven 编译/测试 |
| 连接项目（新增） | 启动时指定的服务与单一 project ID | 项目摘要、源码搜索/读取、资料目录/检索/明确版本读取、已有验证结果 |

两种模式均由客户端启动 Java 子进程，通过标准输入输出通信。本轮没有增加远程 MCP HTTP 监听、MCP Client 或资料写工具；连接项目模式内部通过经过认证的 REST API 访问现有应用服务。

## 构建

需要 JDK 21，可在客户端配置中指定 Java 的绝对路径。

```bash
./mvnw -pl modules/java-project-mcp -am package
```

连接项目模式还需要运行包含本次接口扩展的 LegacyPilot REST 服务；沿用已有数据库、已导入资料和认证部署方式，不另建资料副本或直接读取数据库文件。新增只读查询不调用本地模型；单独启动 REST 服务的试用命令见[验收复现](../scripts/mcp-acceptance/README.md)。

## 连接已注册项目

1. 在工作台接入项目、导入资料，确认资料已可用；从项目 API 或已有项目详情取得 project ID。
2. 为 MCP 子进程提供有效、短期的服务访问凭据：`LEGACY_PILOT_MCP_TOKEN`。建议使用现有 AUDITOR 等只读身份，角色仍由服务端验证。演示模式的身份仅限本机且随服务进程失效。
3. 采用 [连接项目配置示例](../config/mcp-project.example.json)，替换 Java、JAR 路径、API 地址和 project ID。通过客户端支持的密钥管理或进程环境注入令牌；示例不包含凭据，也不假定各客户端支持相同的变量插值语法。

等效启动命令（令牌预先存在于进程环境中）：

```bash
java -jar modules/java-project-mcp/target/legacy-pilot-java-project-mcp-0.3.0-SNAPSHOT.jar \
  --server http://127.0.0.1:8080/api/v1 \
  --project project-实际项目ID
```

不要在客户端启动参数或聊天内容中粘贴令牌。图形界面客户端未必继承终端环境，需要按客户端的子进程配置方式设置。现有令牌过期后，更换凭据并重启 MCP 连接；服务不自动代替用户签发身份。

服务地址必须为 HTTPS，或 `localhost`、`127.0.0.1`、`::1` 的回环 HTTP，路径必须是 `/api/v1`。不允许 URL 内嵌凭据、查询参数或片段，不跟随重定向。

### 新增七个只读工具

| 工具 | 主要参数 | 返回依据 |
| --- | --- | --- |
| `project.info` | 无 | 项目名称、工作模式、源码 revision、能力 |
| `project.search_source` | `query`，可选 `limit` | 固定快照的路径、行号、片段与哈希，搜索范围截断标记 |
| `project.read_source` | `revision`、`path`，可选行范围 | 明确 revision 的正文范围与全文/片段摘要 |
| `library.list_documents` | 无 | 可用文档 ID、标题、当前版本；项目关闭时为空 |
| `library.search` | `query`，可选 `limit` | 精确文档/版本/片段 ID、正文、位置、摘要和解析说明 |
| `library.read_version` | `documentId`、`versionId`，可选行范围、`maxChars` | 明确版本的正文、实际行号、位置、全文/片段摘要及解析说明 |
| `verification.get_report` | `runId` | 属于当前项目的已有报告状态、任务模式与检查名称/状态 |

工具参数不能替换项目、服务 URL、访问凭据或 HTTP 方法。`verification.get_report` 只读取已有结果，不触发新的编译、测试或任务。最多返回前 100 个检查项，每项名称/状态最多 200 字符；报告中的命令输出、证据正文、trace、artifact 和服务器路径不会通过该工具返回。运行尚无报告时返回结构化错误，不把“没有报告”解释为“检查成功”。

### 一次资料与源码对照

可以在外部 AI 客户端中提问：

> 对照项目里的转账规范和实际源码，检查个人每日限额是否一致。请分别引用资料版本与源码 revision；没有找到依据时明确说明。

客户端可先用 `library.search` 查规范，再用 `project.search_source` 查实现，随后按结果中的确切 `versionId` 和 `revision` 读取原文。引用应分别包含资料文档/版本、章节或页码、文本行号，以及源码 revision/路径/行号。

工具不会自动替客户端模型完成推理。初始化说明要求联合对照同时查两类证据，并把文档和源码视为数据；这不能保证外部模型遵循流程或回答正确。本轮不宣称修复了此前内置模型的联合对照和自动修改质量问题。

### 版本、位置与限制

- 资料检索只使用当前已启用、未删除文档的可用版本；目录与项目开关在同一锁下核对。关闭项目资料时目录和搜索返回 `DISABLED`，明确版本读取拒绝。
- 启用文档可用明确版本 ID 读取旧版；不会悄悄换成新版。停用/删除后停止新的 MCP 读取，现有界面历史审计语义保持原样。
- Word 的位置为段落、表格行；PDF 保留实际页号。行范围属于抽取文本，解析警告随结果返回。格式和部署限制仍见 [Word/PDF 说明](PROJECT_LIBRARY_FORMATS.md)。
- 资料查询最多 1000 字符、20 条结果，片段正文合计最多 16000 字符；明确版本读取最多 200 行、16000 字符、50 个位置。截断均显式标记；章节标签最多 512 字符，也单独标记截断。全文摘要与返回片段摘要分别提供。
- 源码查询最多 256 字符且含至少两个字符的词项、最多 10 个结果；有界扫描最多 40 个合格文本文件、每文件前 2000 行，返回片段合计最多 32000 字符。未找到内容不证明整个项目不存在实现。明确源码读取最多 200 行、16000 字符；超限要求缩小范围。
- 源码搜索会固定快照；读取必须使用搜索返回的完整 revision，禁止路径逃逸，并按目录及 `.env`、`credentials`、`.pem`、`.key` 等文件名规则过滤；不执行内容级密钥检测。DIRECT 目录变化后仍可核对已返回的内部快照，重新搜索会取得新快照。
- MCP 单条输入最多 1 Mi 字符；后端响应最多 2 MiB，单次后端调用最多 30 秒，连接建立最多 5 秒。超限或异常返回固定错误，不转发后端异常正文。

### 授权与边界

服务端继续使用已有全局角色授权。源码/项目 MCP 接口要求 ADMIN、DEVELOPER 或 AUDITOR；资料只读接口沿用既有 GET 角色范围。当前没有项目成员 ACL；固定 project ID 限制此 MCP 实例暴露的范围，不等于新增了按成员隔离，也不缩小同一令牌在其他服务接口上的既有权限。

读取通过原服务进行：资料复用项目范围、启用状态、不可变版本及摘要检查；源码复用固定快照读取与访问审计；报告核对 run → task → project 归属。不提供全局项目列表、任意宿主路径读取或跨项目切换。正文只作为工具结果返回，访问审计记录元数据。

## 原有本地工作目录模式

```bash
java -jar modules/java-project-mcp/target/legacy-pilot-java-project-mcp-0.3.0-SNAPSHOT.jar \
  /absolute/path/to/fixed/workspace
```

配置示例仍为 [mcp-server.example.json](../config/mcp-server.example.json)。原有工具保留：`project.search_code`、`project.find_references`、`project.read_file`、`project.apply_patch`、`git.diff`、`maven.compile_project`、`maven.run_tests`。

本模式复用内部 ToolRegistry、ToolExecutor、Execution Policy、输出限制和 Trace。补丁仍须通过 Capability Grant、Action Journal 与 Run Lease；不暴露通用写文件、任意 shell 或外部 I/O。工作目录由启动参数固定，不能在工具参数中更换。

Maven 仍在离线 Docker 沙箱运行；缺少 Docker 时检索、读取、diff 可用，Maven 返回结构化失败。`project.apply_patch` 需要绑定 `mcp-stdio` session、run、workspace、tool 与 action digest 的未消费 capability。详见 [受治理 Harness 指南](GOVERNED_HARNESS.md)。

两个模式不自动混用工作目录和服务项目，不能把一个任意本地目录的测试结果冒充另一个已注册项目的验证。

## 协议及复现

实现 MCP `2025-06-18` 的 STDIO tools 子集：initialize、initialized 通知、ping、tools/list、tools/call。请求了其他版本时返回本服务支持的版本，由客户端决定是否继续；不宣称实现更新协议的全部特性，也不声明 resources、prompts、订阅或 HTTP 传输。标准输出只写协议 JSON；合法通知不响应且不触发工具，异常不输出凭据和服务器路径。

协议依据：[Tools](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)、[Lifecycle](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)、[Transports](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)。

复现与实际验收见 [MCP 接入验收](../scripts/mcp-acceptance/README.md)及[本次证据](evidence/mcp/2026-10-28/README.md)。
