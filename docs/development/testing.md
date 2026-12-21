# 测试与回归指南

RoadWeaver Remastered 的测试体系分为 **离线 JUnit 核心回归**、**Fabric 平台/打包对照测试**、**真实服务端 GameTest**、**Python 契约与证据工具** 以及 **Windows 两阶段校验脚本**。

---

## 1. 核心回归套件（`:common:roadJUnitRegressionSuite`）

> ⚠️ **注意**：`common/build.gradle` 中标准 `test` 任务通过 `exclude '**/*'` 禁用默认扫描，并显式依赖自定义的 **`roadJUnitRegressionSuite`**（`JavaExec` 入口 `net.shiroha233.roadweaver.RoadJUnitRegressionSuite`）。执行测试请直接运行该任务或 `:common:test`。

```powershell
# 运行完整的 3400+ 项离线 JUnit 回归（含算法、持久化、路由、配置一致性与架构守卫）
./gradlew :common:roadJUnitRegressionSuite

# 若在非 Windows 环境跳过 Windows 文件共享锁用例，可传 --portable 参数：
./gradlew :common:roadJUnitRegressionSuite --args=--portable
```

通过标准：输出必须包含且仅包含一条完整摘要：
`RoadJUnitRegressionSuite: PASS tests=<N> skipped=0 aborted=0 failed=0`（`N > 0`）。

### 常见定向离线回归 / 基准任务

`common/build.gradle` 还登记了多项独立 `JavaExec` 定向任务，例如：
- `:common:routeSmootherRegression` / `routeCodecRegression` / `routeSegmentMapperRegression` / `routeRoadDataPatcherRegression`
- `:common:structureAvoidanceRegression` / `roadDataValidatorRegression` / `roadWholeFlowSimulation`
- `:common:savedRouteProfileReplay` / `savedTerrainExport` / `sharedTopologyReplay`（可通过 `-PrqArgs=...` 传参）
- `:common:coarseLaneCountBoundary`（GPU 粗采样 lane 显存边界测试）

---

## 2. Fabric 平台测试与 GameTest

```powershell
# 1. 运行 Fabric 平台 JUnit 测试（会先执行 :fabric:remapJar，对照真实 Diorama 发行包验证 Mixin/反射）
./gradlew :fabric:test

# 2. 仅编译真实服务端 GameTest 源码（快速验证编译兼容）
./gradlew :fabric:compileGametestJava

# 3. 启动独立服务端运行完整 Fabric GameTest（报告输出至 fabric/build/reports/gametest/results.xml）
./gradlew :fabric:runGametest
```

---

## 3. 一键两阶段校验脚本（Windows PowerShell）

仓库根目录提供了 `verify.ps1`，按顺序严格检查：
1. `python scripts/audit/check_source_sizes.py`（全语言源码 `<= 1000` 有效行守卫）
2. 阶段 1：`:fabric:test :fabric:compileGametestJava`
3. 阶段 2：`:common:roadJUnitRegressionSuite`（带守护进程连接故障有限重试，不误杀宿主 Java 进程）

```powershell
.\verify.ps1
```

---

## 4. Python 契约与证据工具测试

GitHub Actions 工作流（`.github/workflows/contract-check.yml`）会在每次 `push` 与 `pull_request` 自动运行以下检查：

```powershell
# 1. 冻结旧版 API 与资源契约校验（需提供 PlainCraft-Worldgen-API 路径）
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api

# 2. 契约工具单元测试（含故意破坏负例）
python -m unittest discover -s scripts/parity -v

# 3. 性能回填与路线证据汇总工具测试
python -m unittest discover -s scripts/evidence -v
```

实用性能汇总脚本（配合运行时 JVM 诊断日志使用）：
```powershell
python scripts/evidence/summarize_backfill_timings.py <服务端日志路径>
```

### 局修窗口诊断

在离线回放或游戏的 JVM 参数中加入 `-Droadweaver.localSearchDiagnostics=on`，日志级别使用 `INFO`。移除参数即可关闭逐趟汇总。按线程、起终点、冲突中心和 `nestedDepth` 配对，沿下列记录查找本次搜索停在哪一步。

- `[ROAD-LOCAL-WATER]` 记录走廊预查。`[ROAD-LOCAL-TRACE]` 的 `wetBlocked=true` 表示先试陆路，`terrain=reused` 表示本趟沿用同一窗口的地形表。`sampledY` 是地表高度，`start` 和 `goal` 保留接回道路所用的端点。
- `stop=state_limit` 或 `wall_timeout` 说明仍有待搜索状态。`no_path` 说明本趟队列耗尽。`cancelled` 和 `exception` 附带 `stage` 和异常原文，采样后端抛出的缺列坐标可从 `error` 读取。
- `gradePruned`、`protected`、`obstacle`、`foldPruned` 分别记录坡度、保护、额外障碍和确定折返冲突的剪枝次数。`foldDeferred` 计入待复核的折返冲突。计数按搜索分支累计，同一列可被多次访问。
- `[ROAD-LOCAL-OBJECTIVE]` 记录造价与长度队列共享的总额度和切换原因。`no_cost_candidate` 表示造价搜索到达切换点还没有交付候选，`candidate_rejected` 表示已有候选被退回。
- `accepted` 和 `rejected` 只统计本趟验收回调的返回值。结合 `[ROAD-PROFILE-CANDIDATE]`、`[ROAD-PROFILE-FOOTPRINT]` 和 `[ROAD-PROFILE-SEARCH]` 核对纵坡、整幅冲突与最终接纳情况。
- `sampleUs`、`prepareUs`、`searchUs`、`validationUs` 分别统计采样、其余准备工作、搜索和验收。`foldWithinSearchUs` 已计入 `searchUs`，嵌套局修已计入父候选的 `validationUs`。走廊预查另计。

### 道路全链路节点诊断

需要追踪从开局预热到区块落块的单次道路时，在游戏 JVM 参数中加入 `-Droadweaver.roadFlowDiagnostics=on`，日志级别使用 `INFO`。该参数同时启用局部搜索的逐趟拒绝计数、状态/墙钟预算、采样/准备/搜索/验收耗时和折返冲突计数，统一写入 `[ROAD-FLOW] phase=route.local_search`。无需另开 `roadweaver.localSearchDiagnostics`。关闭该参数或设为 `off` 后不输出 `[ROAD-FLOW]` 逐项记录；如果也未开启独立的 `roadweaver.localSearchDiagnostics`，就不会创建局部搜索计数器。参数在诊断类首次加载时读取，启动游戏前设置。

- `initial.*` 记录初始拓扑规划、河流预热、长城就绪等待、开局道路波次与恢复入口。
- `route_batch.*` 记录候选过滤、首轮规划、局修、连通补边、保存、发布及整批结束，包含阶段耗时和实际数量。
- `path.*`、`candidate.*` 使用连接端点关联寻路缓存命中、搜索、候选顺序、纵断面与跨度、施工高度修复、结构/路幅定稿、村口接驳和保存结果。坡度拒绝记录 `ProfileConflict` 的实际原因和站点。
- `candidate.finish` 记录裁剪后无站、站数不足、求坡/净空拒绝、调用方验收、停写和发布失败等终态，并带上最后处理阶段；异常附带类型和原消息。
- `runtime.generate.*`、`runtime.publish.*` 区分道路生成结果和服务端连接表接纳结果，记录取消、换代、删除、状态更新拒绝、异常和排队到发布耗时。
- `readiness.region.end`、`worldgen.plan.compile` 记录 Chunky 区域就绪与区块施工计划的实际终态、重试原因和耗时。
- `construction.prewarm.*` 记录安全施工类与区块计划预备的排队、去重/容量跳过、执行和失败耗时。
- `construction.*` 记录施工计划加载、九个邻块准备、道路切片让出/完成、拒建缺口重写、台账提交和事务释放。切片日志包含维度、区块和道路指纹，可与已有拒建站点日志配对。
- `route.local_search` 记录每趟地表/隧道局搜的起终点、窗口、路宽、坡度、采样列数、地形缓存状态、预算上限、停止原因，以及 `protected`、`obstacle`、`vertical`、`fold`、`wet` 等拒绝计数。`stop=state_limit` 或 `wall_timeout` 归类为预算截断，`stop=no_path` 归类为本趟队列耗尽。

该诊断适合短时定位开局耗时、单条路线无结果和单区块施工尖峰。逐路与逐片记录量会随处理规模增长，定位结束后移除 JVM 参数即可恢复常规日志量。

该开关还统一启用 `[CHUNK-REPLAY-TIMING]`、施工阶段及 `[CONSTRUCTION-LEDGER-TIMING]`。区块回填记录 `tick`、`resumed` 和 `preloaded`，施工让出记录最后处理的站号及刻号。结合相同区块和道路指纹，分别检查写方块、跨刻等待及结案写盘的时间。

同一整路候选的多窗口、平台与嵌套局修共享首次恢复的截止时间，使用 `gradeRepairWindowBudgetMillis`。`[ROAD-PROFILE-STOP] reason=route_deadline` 表示停止新增候选。单次同步验收在返回检查点后响应预算。`[ROAD-PROFILE-GRADE-EXCEPTION]` 记录已通过施工上下界的短坡例外，`[ROAD-PROFILE-GAP]` 记录局修无解后实际保留的缺口站区间。

### 逐路精采输入录制

在诊断用 JVM 参数加入 `-Droadweaver.recordTerrain=832,304`，任一端点为该坐标的两个方向均会录制。`on` 录制全部连接，默认 `off`。压缩文件写入存档的 `roadweaver-diagnostics/terrain/`，后缀为 `.rwterrain.gz`，完成日志包含列数、缺列数和不完整原因。

v2 文件包含世界生成指纹及其 schema/data 版本、种子、维度、海平面、宽度、现有路线规划指纹载荷、本路实际寻路参数、交给精修的粗稿与逐站模式，以及本次精采实际查询到的三张高度图和冷缓存缺列。`RecordedRoadTerrain.read` 继续读取 v1 文件，旧文件没有的版本和配置字段返回空值。配置快照由道路入口按需提供，录制关闭时不会构造该 JSON。并行修坡任务继承所属录制会话，池线程退出后恢复原会话。多条道路互不混入样本。

测试侧 `RecordedRoadTerrain.read` 重开文件并提供精采后端，可复用记录过的网格、逐列和整块读取。读取未记录列时抛出具体坐标。未结案请求、列值冲突、列数触顶和文件截断会阻止完整回放。录制只保留精采实际读取的高度列和当前配置身份，不会生成结构快照或河流/长城保护快照。重放整条生产道路仍需另行提供这些输入。
