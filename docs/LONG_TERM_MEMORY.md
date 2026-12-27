# 项目长期记忆

LegacyPilot 在项目范围内保存约定、决策、源码事实和已经验证的操作经验，供新的会话按需参考。内容对当前具备项目读取角色的成员可见。首版不提供私人记忆；用户隔离是后续个人记忆上线的前提。

## 开始使用

选择项目后，点击工作台的“项目记忆”。输入主题和内容可以保存项目约定或决策；也可以在主输入框发送：

```text
记住：新增第三方依赖前先说明必要性，并运行相关测试。
```

明确的单条保存请求直接生效，不创建 Task、Run 或工作区。无项目时先提示关联项目，一般聊天仍可继续。“记住刚才的内容”等含糊请求会要求提供具体约定；混合执行请求继续经过自然路由，不作为单条记忆吞掉。

新建同一项目的对话后，相关记忆会加入回答上下文。“参考了 N 条项目记忆”可以展开查看使用的版本、内容、适用条件和来源。这里表示材料进入过上下文，并不证明模型每句话都正确使用了它。源码事实仍以固定版本源码证据为准。

管理页支持搜索、筛选、编辑、版本记录、停用、重新确认和删除。可发送“忘记：准确主题”；刚保存完一条记忆后，也可发送“忘记这条约定”。无法唯一确定条目时要求选择。

## 内容与核验

| 类型 | 接受要求 |
| --- | --- |
| PROJECT_RULE | 用户明确保存或确认的项目约定；标记为用户声明 |
| DECISION | 用户明确保存或确认的项目决策；保留来源 |
| SOURCE_FACT | 来自同项目对话的真实 evidence ID，由服务端绑定路径、行号、revision 和哈希 |
| VERIFIED_PROCEDURE | 同项目成功 CHANGE 运行、非空且全部通过的验证报告，并填写适用环境 |

SOURCE_BOUND 表示证据已绑定，RUN_VALIDATED 表示关联运行通过验证；两者均不能证明任意自然语言描述必然正确。候选内容和经验的适用性仍需要用户核对。

源码事实不跨 revision 使用；操作经验默认九十天到期，候选默认三十天到期，过期条目不自动召回。编辑和重新确认产生新版本。相同主题的有效条目要求显式编辑原条目，避免静默覆盖冲突内容。

每个项目最多五百条有效记忆、两百条待确认候选；正文和适用条件各最多八百字符，主题最多一百六十字符。达到容量上限提示清理，不静默淘汰已有约定。首版不自动迁移历史会话、旧任务记忆或其他项目的记忆。

## 自动候选

项目记忆默认启用，自动候选默认关闭。开启“自动生成候选”后，新完成的轮次和已终止任务可以进入后台提取；不会回填开启前的历史消息。修改设置会更新提取起点。

后台只产生 SUGGESTED，最多每个来源三条，用户确认后才生效。源码候选必须引用当前来源中存在的证据，操作经验必须关联成功且完成验证的运行。失败、取消、NO_PROGRESS 和仅通过审批都不能当作成功经验。

后台使用独立单线程、持久化作业、租约与来源去重。每个作业最多三十秒、三次实际模型调用，格式纠正和瞬时故障重试各最多一次。实际调用先记账，进程在调用期间中断后，该作业失败关闭，不重新获得模型预算。其他可恢复状态有界处理。队列上限一千，满队列跳过自动提取，不拖累原回答。

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `legacy-pilot.memory.model` | 沿用执行模型 | 使用现有模型客户端，不自动联网或下载模型 |
| `legacy-pilot.memory.daily-calls` | 200 | 所有项目合计的后台提取调用上限，按 UTC 日期计数 |
| `legacy-pilot.memory.daily-tokens` | 100000 | 实际返回用量累计达到上限后，不再开始新调用 |
| `legacy-pilot.memory.context-token-budget` | 12000 | 用于估算记忆可用空间，不改变已有源码片段预算 |

单次模型返回可能使每日 token 用量越过阈值；之后停止新增调用，不将估算值宣称为模型 tokenizer 的精确计数。作业状态、调用次数、耗时、tokens 和停止原因保存在 `memory_jobs`。

## 召回、任务与故障

首版采用受容量限制的词法检索，覆盖中文双字片段、英文标识符和路径，并设置相关性阈值。最多八条，序列化后的内容不超过一千二百估算 token，且按进入记忆检索前的上下文剩余估算空间取百分之十；来源和元数据也计入打包预算。此过程不调用模型。

长期记忆不参与决定当前用户是否授权执行修改。路由先处理当前请求和最近六轮上下文，随后检索并持久化快照。普通感谢、方案讨论不会因历史记忆升级为修改任务。

任务首次启动固定记忆版本，后续编辑、停用或删除不改变其计划和审批摘要。首版恢复、重试和重新规划都继续使用原快照；希望使用新记忆时创建新的任务。未来可增加明确选择新快照的重新规划入口，并重新审批。

聊天在记忆不可读取时降级并显示“本轮未使用长期记忆”。新 CHANGE 请求会暂停交接并提示重试，避免带着不可读取的项目约定执行；模型不能自行关闭记忆。项目移除后禁止召回、管理和后台写入。已启动任务仍使用自己的固定快照和既有恢复流程。

## API

写操作需要 DEVELOPER；读取沿用现有 API 的读取角色。首版仅接受 PROJECT 范围，明确提交 USER scope 返回错误。身份、项目关系、源码与验证信息均从服务端取得。

- `GET /api/v1/projects/{project}/memories?status=ACTIVE&query=依赖&offset=0&limit=100`
- `POST /api/v1/projects/{project}/memories`
- `GET /api/v1/projects/{project}/memories/{id}`
- `PATCH /api/v1/projects/{project}/memories/{id}`
- `GET /api/v1/projects/{project}/memories/{id}/versions`
- `GET /api/v1/projects/{project}/memories/{id}/events`
- `POST /api/v1/projects/{project}/memories/{id}/confirm`
- `POST /api/v1/projects/{project}/memories/{id}/reject`
- `DELETE /api/v1/projects/{project}/memories/{id}?expectedVersion=1`
- `GET/PATCH /api/v1/projects/{project}/memory-settings`
- `GET /api/v1/conversations/{conversation}/turns/{turn}/memory-usage`

写操作要求 Idempotency-Key；更新、确认、停用、删除需携带 expectedVersion，设置更新使用 version。同键重试返回原结果，不同请求复用键或过期版本返回 409。

创建例子：

```json
{
  "scope": "PROJECT",
  "kind": "DECISION",
  "topic": "记忆存储",
  "content": "首版使用现有数据库，不新增向量服务。",
  "conditions": "首版项目记忆",
  "suggested": false
}
```

创建源码事实还需 sourceTurnId、evidenceId；操作经验还需 runId 和 conditions。客户端不能设置 verified 状态。确认/拒绝请求为 `{"expectedVersion":1}`；停用为 `{"action":"DISABLE","expectedVersion":1}`。

H2 与 PostgreSQL 通过 V8 增量迁移创建独立记忆表。原 TaskMemory 文件、旧 Task/Run API、CLI、MCP 和 Eval 的默认行为保留，首版自动召回仅接入 Web 会话执行链路。

## 删除与记录保留

删除立即停止后续召回，当前版本退出检索，并抑制相关来源的自动再次提取。历史回答、版本正文、已启动任务的快照仍按会话和执行审计保留；普通删除不代表从历史、备份中彻底清除。需要重新保存同一来源时，必须由用户明确操作。

审计事件只记录身份、条目/版本 ID、动作和时间，不把正文写入普通日志。凭据特征拦截只是一层过滤，不能识别所有私人信息；项目记忆界面明确提示其共享范围。

## 验证

执行 Java 全仓验证、Web 生产构建和浏览器回归。新增测试覆盖幂等与并发版本、跨项目来源、源码版本失效、凭据拦截、候选确认、调用预算、删除抑制、任务快照和服务重启。

检索对照集在 `modules/eval-harness/src/test/resources/memory/recall-cases.json`，六十个手工标注问题，重复三次，生成 `modules/eval-harness/target/memory-recall-evidence.json`。它衡量词法召回，不证明模型理解或端到端任务成功率提高。真实本地模型证据另行记录，不能把少量闭环实测当作统计显著的能力提升。

本次实施的构建结果、真实模型闭环、失败停止记录和检索评估见 [2026-10-22 验收记录](evidence/memory/README.md)。
