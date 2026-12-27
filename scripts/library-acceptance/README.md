# 项目资料库验收复现

本目录提供固定质量样本与真实本地模型 API 驱动脚本。2026-10-23 完整结果和边界见 [第二阶段报告](../../docs/evidence/library/phase2/README.md)。脚本仅使用 Python 标准库；需要已构建的 LegacyPilot、本地演示身份接口、模型服务及允许读取输出目录的本地演示服务。

## 质量对照

先按 [演示说明](../../deploy/demo/README.md) 启动独立的本地测试环境，保持服务、模型、temperature、源码与资料一致。默认 API 是 `http://127.0.0.1:18083/api/v1`，可用 `--base` 指定实际端口。应用输入预算 12000 不会自动配置模型窗口；本轮正式结果使用实际确认的 16384 窗口，原 4096 窗口会溢出。窗口配置步骤见演示说明，结束后恢复原设置。

```bash
python3 scripts/library-acceptance/run_quality.py \
  --base http://127.0.0.1:18083/api/v1 \
  --output /absolute/path/to/quality-run \
  --workers 2
```

`dataset.json` 包含事先固定的 40 题、必需片段与关键词筛查规则。脚本创建合成源码和 8 份资料，每题新建会话，交替 AUTO/OFF 顺序，重复三次，共 240 次。输出包括 `fixture.json`、`answers/` 和 `quality-results.json`；用同一输出目录可跳过已有结果续跑。服务数据必须仍然可用，且固定资料和源码不能变化；跨服务重置、窗口或候选二进制变化应使用新目录。`--limit` 只适合试跑，不能称为完整评测。

关键词筛查只是初筛。必须复核整段回答是否真正回答问题、是否自相矛盾或添加无依据事实；本轮 `whole-answer-review.json` 是绑定具体回答哈希的 Codex 助手复核，不能自动套用到未来答案，也不代表独立专家评分。AUTO/OFF 是包括产品路由的对照，不是盲测模型裸能力。

## 六个修改场景

```bash
python3 scripts/library-acceptance/run_execution.py \
  --base http://127.0.0.1:18083/api/v1 \
  --output /absolute/path/to/change-run \
  --wait-for-quality /absolute/path/to/quality-run/quality-results.json
```

可省略 `--wait-for-quality` 直接开始。脚本创建六个独立合成工程，固定资料版本，只允许精确预期的唯一源码改动；若到达审批，使用独立演示审批身份核对源码和资料快照后只批准一次。它可能修改这些新建合成目录，不能指向真实业务工程。成功需服务端运行成功、外部精确源码核验通过、原测试与 POM 不变；失败轨迹全部保留。本轮六次均在补丁和审批前停止，未执行编译验证。

会话凭据只驻留内存，不写入输出。脚本会在本地服务产生项目、会话和执行记录；新目录复跑会创建新记录。完整产物应核对无凭据后再分享。

## 容量与工程门禁

在仓库根目录运行完整验证：

```bash
./mvnw verify
cd apps/web
npm run build
npm run test:e2e
```

浏览器测试需要按 [E2E 指南](../../deploy/e2e/README.md) 启动配套服务。真实数据库/Docker 门禁还需要可用 Docker；缺少集成环境导致跳过的构建不能作为本轮同等证据。

只复现格式、计数容量和真实原件配额，可在仓库根目录运行：

```bash
./mvnw -pl apps/server -am test \
  -Dtest=DocumentParserWorkerTest,ProjectLibraryCapacityTest,ProjectLibraryStorageQuotaTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

富格式需已验证的 macOS 沙箱。容量测试实际生成 200 份、10000 片段，另有约 496 MiB 原件准入测试；预留临时磁盘空间。结果写入 `apps/server/target/project-library-capacity.json` 与 `project-library-storage-quota.json`。冷启动、重建和并发导入延迟应与预热 300 ms 指标分别报告，不能只选较快一次。原件配额大载荷保持排队，不作为全文解析吞吐结果。
