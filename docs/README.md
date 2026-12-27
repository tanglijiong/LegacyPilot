# LegacyPilot 文档导航

本目录是 LegacyPilot 的规划基线。发生范围冲突时，优先级依次为：PRD 的 MVP 边界、架构决策、路线图、Backlog。

| 文档 | 解决的问题 |
| --- | --- |
| [PRD](PRD.md) | 为谁解决什么问题、MVP 做到什么程度、如何验收 |
| [技术架构](ARCHITECTURE.md) | Agent 如何运行、组件如何协作、安全与验证如何落地 |
| [仓库结构](REPOSITORY_STRUCTURE.md) | 代码和资源放在哪里、模块边界是什么 |
| [路线图](ROADMAP.md) | v0.1 到 v0.4 的阶段目标与退出条件 |
| [MVP Backlog](MVP_BACKLOG.md) | 可以直接创建为 GitHub Issues 的 20 项工作 |
| [架构决策](DECISIONS.md) | 已确定的关键取舍及其原因 |
| [长期任务：基础闭环](NEXT_TASK.md) | 已完成 Issue 02–04 的执行说明与验收结果 |
| [长期任务：安全工具运行时](NEXT_TASK_ISSUES_05_10_11.md) | 已完成 Issue 05、10、11 的安全设计、实现与验收结果 |
| [长期任务：Java 代码智能](NEXT_TASK_ISSUES_06_09.md) | 已完成 Issue 06–09 的索引、依赖图、混合检索与上下文验收结果 |
| [长期任务：Agent 执行闭环](NEXT_TASK_ISSUES_12_16.md) | 已完成 Issue 12–16 的模型网关、Agent Loop、审批、验证和可观测性验收结果 |
| [MCP、Demo 与 Eval](NEXT_TASK_ISSUES_17_20.md) | Issue 17–20 工程验收结果与仍需人工完成的发布动作 |
| [可恢复长任务 Harness](NEXT_TASK_ISSUES_21_26.md) | 已完成 Issues 21–26 的版本化状态、Journal、Lease、持久 Trace、Memory 与故障验收 |
| [受治理工具链与模型韧性](NEXT_TASK_ISSUES_27_32.md) | 已完成 Issues 27–32 的规划、实现与验收结果 |
| [恢复机制运维指南](RESILIENT_HARNESS.md) | 版本化状态、Journal、Lease、Trace、Memory 与故障恢复 |
| [受治理 Harness 指南](GOVERNED_HARNESS.md) | Policy、Capability、MCP 写工具、模型路由、Vector/Reranker 和 Docker 依赖治理 |
| [下一阶段长期任务：v0.2 收口与精简 v0.3](NEXT_LONG_RUNNING_TASK_V0_2_V0_3.md) | 20–30 任务、可恢复模型实验、对比指标、失败分类和静态 Dashboard |
| [下一阶段长期任务：面试级 Web 产品化](NEXT_LONG_RUNNING_TASK_WEB_PRODUCTIZATION.md) | 一键演示、异步执行、实时进度、源码证据、审批恢复和端到端验收 |
| [银行内网 PoC 交付计划与状态台账](BANK_POC_DELIVERY_PLAN.md) | 银行内网可交付范围、阶段状态、交付物和最终验收条件 |
| [银行内网 PoC API 契约与操作示例](BANK_POC_API.md) | 管理员 OpenAPI、统一执行流程、错误码和关联 ID 契约 |
| [银行 PoC 安全架构与威胁模型](BANK_POC_SECURITY.md) | 信任边界、数据流、RBAC、端口、威胁控制和残余风险 |
| [银行 PoC 运维手册](BANK_POC_OPERATIONS.md) | 启停、备份恢复、升级回滚、监控告警和容量基线 |
| [银行 PoC 验收手册](BANK_POC_ACCEPTANCE.md) | 自动化、安全、功能、模型、运维和发布证据项 |
| [银行 PoC 发布检查表](BANK_POC_RELEASE_CHECKLIST.md) | 已通过证据、技术环境阻塞项与解阻输入 |
| [Quickstart](QUICKSTART.md) | 在新环境构建、运行 Eval、启动 MCP 和排查常见故障 |
| [ANALYZE 与 EXPLAIN](READ_ONLY_TASK_MODES.md) | 创建只读分析/讲解任务、查看带源码证据的结构化结果 |
| [Web 工作台原型](WEB_PROTOTYPE_PLAN.md) | 第一阶段范围、验收路径和本地运行方式 |
| [项目级资料库功能规划](PROJECT_LIBRARY_PLAN.md) | 文本资料导入、版本、问答引用、任务依据、实施顺序与验收门槛（首版已实现，保留规划基线） |
| [项目资料使用说明](PROJECT_LIBRARY.md) | MD/TXT 导入、每轮参考方式、原文引用、历史版本、任务依据和当前限制 |
| [ADR-023：项目资料版本与执行快照](adr/023-project-library.md) | 独立资料模型、检索范围、任务快照与权限边界提案 |
| [MCP Server](MCP_SERVER.md) | 本地目录/连接项目 STDIO 配置、资料与源码工具及授权边界 |
| [MCP 对外能力扩展计划](MCP_SERVER_PLAN.md) | 2026-10-28 范围、接入方式与验收条件 |
| [Eval Harness](EVALS.md) | 五任务数据集、指标和基线解释 |
| [Eval Dataset v2 与 Fixture 治理](EVAL_DATASET_V2.md) | v0.3 manifest、fixture provenance、哈希和文件范围约束 |
| [公开演示证据](PUBLIC_DEMO.md) | 无 reference overlay 的真实模型演示、完整性检查与媒体文件 |
| [面试演示、架构图与答辩](INTERVIEW_DEMO.md) | 8–10 分钟与 3 分钟脚本、故障恢复、架构叙事和答辩材料 |
| [v0.3.0-rc.1 候选发布说明](RELEASE_CANDIDATE_V0.3.md) | 固定 revision、质量门槛、已知限制和候选发布判定 |
| [v0.2 迁移说明](MIGRATION_V0.2.md) | 从 v0.1 状态、授权、模型、检索与 Docker 契约迁移到 v0.2 |
| [v0.2 发布清单](RELEASE_CHECKLIST_V0.2.md) | v0.2 工程、验证与发布证据 |
| [依赖升级审阅](DEPENDENCY_REVIEW_2026-08-29.md) | v0.2 发布时九个 Dependabot 大版本 PR 的处置 |

## 版本定义

- **v0.1 Vertical Slice**：一条需求从输入到验证报告完整跑通。
- **v0.2 Strong Harness**：强化 MCP、上下文压缩、记忆、审批与恢复能力。
- **v0.3 AgentOps**：形成 Eval、指标、成本和 Dashboard 闭环。
- **v0.4 Modernization**：支持 Java 升级，并探索 COBOL 业务规则提取。

## 文档维护规则

1. 新功能必须能映射到 PRD 中的用户价值或成功指标。
2. 改变模块边界、安全模型或状态机时，先新增或更新 ADR。
3. Issue 完成后同步更新路线图状态，避免文档与实现脱节。
4. v0.1 期间优先保证端到端闭环，不用“未来扩展性”制造无必要抽象。

- [项目资料 Word/PDF 格式范围](PROJECT_LIBRARY_FORMATS.md)
- [项目资料第二阶段验收](evidence/library/phase2/README.md)

- [项目 MCP 扩展验收](evidence/mcp/2026-10-28/README.md)

- [MCP Docker 补充验收](evidence/mcp/2026-10-29/README.md)
