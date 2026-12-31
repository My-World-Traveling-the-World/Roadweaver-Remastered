# 性能优化与 OpenCL 加速

RoadWeaver Remastered 针对主世界“开局等待”、“游玩期卡顿”、“区块施工主线程尖峰”与“显存/CPU 争抢”做了系统级调度设计。

局修在单个窗口内共用水域预查和搜索的样本表。建筑局修的同一切片跨地表、隧道及硬绕行阶段复用输入，路宽、坡限、建筑净空、水域费用和候选验收仍各自计算。`[ROAD-LOCAL-TRACE]` 的 `sampleRequests` 表示本趟传给采样器的列数，`sampleReuse` 表示本窗口直接复用的列数。45 列离线夹具中，预查先读两列，首趟搜索再请求 43 列，第二趟请求为零。这些数字描述接口请求，后端本身已有世界级缓存。

`[ROAD-LOCAL-WATER]` 补充 `newColumns`，局部拼接的成功、失败日志补充 `totalPlanMs`，最终无路异常记录实际尝试数。不同接点的拼接候选仍分别求场，累计规划耗时用于区分采样准备和求解成本。整轮预热、真实区块施工和二十倍提速尚无本批实测证据。

### 2026-12-27 连接恢复和首块计时

- `ROAD-CONNECTION-BUDGET` 在原始精修中给后续局修留下总额的四分之一。其余时间里前置绕行至多使用一半，未用的留给纵坡。默认 20 秒精修中，前置绕行至多 7.5 秒，纵坡至少有 7.5 秒恢复额度，另有 5 秒给拼接和重算。粗搜单独计费。`activeMs` 记录墙钟，`chargedMs` 记录本次实际扣减，`reservedMs` 记录本阶段不可借用的余额。正常验收和收尾也占用墙钟。
- `ROAD-ORIGINAL-COLUMNS` 将生成器回源时间 `computeMs` 分成 `bridgeComputeMs` 和 `otherComputeMs`。`bridgeChecks`、`bridgeAirSkips`、`bridgeComputations` 分别是桥面判水检查、天然地表之上的跳过和实际回源。桥面净空需要计划水文、世界和存档证据时仍用相应来源。本候选没有可靠地表高度或判水区间与地形相交时回源检查。
- 合路摘要依次看 `merged`、`acceptedAtCommit` 和 `retainedFingerprints`，分别是入选候选、提交通过和最终保留的改写指纹。`refineAwaitMs` 已包含 `serverPumpMs`，`candidateCommitMs` 已包含 `worldCheckMs`。再用 `overlapMs` 与 `bridgeShareMs` 区分重叠消解和共桥检查。逐路复核见 `ROAD-MERGE-VALIDATE` 与 `ROAD-STRUCTURE-TIMING`。
- `INITIAL-ROAD-COVERAGE-QUEUED` 是整网施工入队，`INITIAL-ROAD-FIRST-CHUNK` 只记录入队后首个在路网范围内、完成路面或桥面施工且已提交台账的区块。`source=worldgen` 来自区块生成，`source=loaded` 来自加载补建。`elapsedMs` 从入队计时，`transactionWallUs` 为该事务截至结案的墙钟，跨刻时包含让步。实际落块要结合完整区块存档检查。`INITIAL-ROAD-COVERAGE-TIMING` 记录队列排空。

### 2026-12-27 开局重复计算与诊断

- 粗稿采集与回放共用输入复核。`ROAD-COARSE-FRONTIER` 将候选窗口、网格、首稿与新稿接坡缺额和处理时间记在一起。只在首轮各方向已经比较完、路径避开建筑、地形完整时尝试优先修复集中的缺坡。选线仍可使用整条宽走廊。
- `ROAD-ORIGINAL-COLUMNS` 的 `unique` 是当前作用域内成功读取的不同列，`batchHits` 是首次遇到该坐标时从同批取回的列。`hits` 包含本作用域及批次命中。只交接生成器原始列，施工方块、实际水位与保护条件在使用时重新判断。
- `ROAD-QUALITY-CANDIDATE` 用 `rebuild_rejected` 表示走廊限制或几何重建未产出候选，`validation_rejected` 表示已重建而发布复验失败。`rebuildUs`、`validationUs` 分别统计两段耗时。候选比较计算完整路线反转次数，按需生成摆幅和腿长分位数。
- 粗地形加载日志按每次区域请求统计内存、磁盘、新采、等待和接管。补片独立统计。并行工作耗时可以超过同批墙钟，共用在途任务时等待方只记等待。

### 2026-12-23 旧版性能候选复核

旧版 D2 的粗采样提交间隔已经迁移到当前实现。`CoarseTerrainTileSampler` 对同一逻辑瓦片只调用一次 `RuntimeCoarseGpuBudget.awaitTileSubmitInterval()`，分带仍分别取得预算额度并在带间检查让路。开局预热和 Chunky 预热不分带，避免为游玩期让路机制支付重复 kernel 启动开销。

当前主寻路入口是 `BandPathfinder`，旧版 `BasicAStarPathfinder` 的装箱和邻居判定优化不能直接套用。当前离线批只做两项等价优化。结构模板碰撞形状缓存整体 `AABB`，远距查询先拒斥再扫描精确形状。盘山搜索把当前节点稳定性、完整对角步长和八方向长度移出邻居循环。两项都不改变候选、代价或拒绝结果。

后续要改 GPU 占空比、局修输入共享、原语集合或施工切片，必须先用 R7/R10 的同输入日志分离真实计算、等待和写盘时间。当前报告不能证明二十倍提速，离线微优化只用于降低固定热点开销。

本批离线验证已通过 `verify.ps1`，道路回归为 `3776/3776`，Fabric 平台测试和 GameTest 源码编译通过，失败、跳过、中止均为 `0`。正式 Fabric 包大小为 `8,518,940` 字节，SHA-256 为 `5DE7C4D37E5593BDF900C6130C4CC5307CEACC4EC141F2E1AA685C95A029F6C`。性能收益仍需 R7/R10 在相同世界、相同输入和相同运行阶段下取证。

---

## 1. OpenCL GPU 粗采样与 CPU 回退架构

### 分工边界
- **粗地形采样（`OpenCLCoarseHeightBatchSampler`）**：将世界噪声密度图（`DensityGraphProgram`）编译为 OpenCL 内核（`OpenCLCoarseHeightKernel.cl`、`OpenCLDensityGraph.cl`、`OpenCLNoise.cl`），在初始化或大范围批量采样时利用 GPU 并行计算。
- **精确地形采样**：**固定在 CPU 运行**，保证与原版 `NoiseChunk`、含水层及方块级高度逻辑 100% 一致，不提供不可靠的 GPU 开关。

### 安全守卫与自动回退

道路独立管理 OpenCL 设备。与 C2ME 合装时，密度图编译器可通过 `getFallback()` 读取 C2ME DFC 编译前的密度函数。道路切换到 CPU 时，C2ME 继续使用自己的区块生成调度。

`CoarseHeightBatchSamplers` 在编译密度图之前检查 `plaincraft.autotune.openclAllowed`、道路开关和设备偏好。启动策略为 `false`、道路开关关闭或设备选 `CPU` 时，直接创建 `CpuCoarseHeightBatchSampler`。缺省启动策略允许道路独立选设备。

`OpenCLBridge` 枚举各平台支持双精度的显卡，优先选择独显，同档选择显存较大者。AutoTune 发布 `plaincraft.autotune.computePreference=auto` 时，逐设备检查共享内存、显存容量和 AutoTune 型号表，排除受限设备。`gpu` 允许尝试受限显卡。两种模式找不到合适显卡都交给 Java CPU。独立安装时，`AUTO` 保留对 OpenCL CPU 的支持。

1. **样本门槛**：批次样本数小于 `openclMinSamples`（默认 `1024`）时直接走 CPU。
2. **显存预算与 Lane 并发**：读取设备空闲显存并受 `gpuBudgetFreeFraction`（`0.70`）与 `gpuBudgetHardCapMiB`（`4096 MiB`）双重约束；计算并行 lane 数时采用四舍五入边界修正（修复 `8188 MiB` 等略低于整 GiB 时的并行度腰斩问题）。
3. **游玩期让路**。`runtimeCoarseUseCpuInGameplay` 默认开启，普通游玩时出现前台压力就用 CPU 粗采样。`pauseCoarseGpuWhileMapOpen` 和 `pauseCoarseGpuWhileGuiOpen` 分别控制地图和其他界面打开时的 GPU 暂停。
4. **单批回退**。工作缓冲区超出显存预算或设备单次分配上限时，当前批次交给 Java CPU，后续小批次仍可使用设备。
5. **本轮世界回退**。设备枚举找不到匹配的 FP64 设备、加载原生库失败、内核编译或执行失败、采样校验不一致时，后续瓦片走 Java CPU。开局预热的失败记录保留到游玩阶段，在下次 `SERVER_STARTING` 时清除。任务取消和线程中断继续向上传递。

---

## 2. 跨刻分块施工预算与后台预备

定稿施工共享只读建造帧掩码及高程。可变调用方继续使用独立副本，各区块的认领、拒建位图和游标分别持有。一万站直路的 626 次访问样本中，显式建造帧复制分配 `12,590,112` 字节，只读访问分配 `0` 字节。逐块高程克隆也已撤去，该项原始载荷公式为 `4 × 10,000 × 626 = 25,040,000` 字节，公式未包含对象头。

施工缺口事务按空间索引筛选供体附近支路，再按待查支路的完整占地收集接替供体，读取本次事务的最新版本。不可变快照只重建受影响区块的道路引用数组。`[ROAD-GAP-COMMIT-COST]` 记录 `roads`、`reports`、`updates`、`dependencyCandidates`、`changedChunks`、`prepareMs`、`publishMs` 和 `totalMs`。`dependencyCandidates` 统计进入依赖复核的道路次数，准备阶段仍包含映射复制及顺序筛选。

增量施工发现缺口后，`RoadChunkConstruction` 冻结报告并提交到 `POSTPROCESS`。游标在后台事务未完成时留在修复阶段并让出当前刻。后台先原子更新供体与受影响支路，再刷新原区块计划；游标取得当前版本后才继续施工。`RoadConstructionLedger` 通过短期提交租约让前台查询和刻末刷盘立即返回，不等待持久化锁。普通同步世界生成入口保持原流程。`construction.refusal_write.*` 分别记录排队、后台工作和总耗时，`[ROAD-GAP-COMMIT-COST]` 中的发布耗时现在对应后台提交路径。实际整刻收益仍需 R10 测量。

普通水恢复一次遍历正式路幅，收集普通水及缺采样冲突，把连续站合并为保护缺口范围，再对候选完整复验。岩浆等危险流体仍沿既有优先级进入专用恢复。`[ROAD-WATER-GAP-BATCH]` 记录扫描站、列、湿列、缺采样列、缺口站与范围数、扫描完整性和最终拒因。测试中的 41 个离散水站及 41 个连续水站均保持其他可用道路，同输入加载流体查询不超过 200 次。该计数用于确认重复整路扫描已经去除，不能换算为真实服务器加速倍数。

- **4ms 软预算 + 单刻 8 区块上限**（`ConstructionTimeBudget` / `LoadedChunkRoadBackfill`）：
  - 主世界自动回填、玩家附近补建、延迟队列与手绘路线施工共用主线程时间预算（默认 `4_000_000 ns = 4 ms`）与单刻上限，在事务步骤和完整站边界检查额度，下一刻从 `ConstructionTransactionCursor` 断点续铺。
  - 单次世界调用、计划准备或单站桥隧铺面可能超过 4 ms。阶段诊断记录 `maxCallNs` 和 `callsOver4ms`，后续依各阶段单步数据决定是否继续拆分。
- **后台施工计划预热（`RoadConstructionPrewarm`）**：
  - 将冷区块的施工计划编译、不可变建造帧与跨度掩码提前移至后台线程池（单会话最多 `8` 项在途工作），减少主线程首次回填卡顿；当计划版本、配置或世界会话改变时自动作废。

### 已存路线预热与延迟施工冷却日志

启用 `-Droadweaver.roadFlowDiagnostics=on` 并保留 INFO 日志后，`phase=planned-path-prewarm` 记录 `submitted`、`start` 和 `complete` / `cancel` / `error`。`scope` 含世界对象、运行代次和任务编号，`queueUs` 与 `executionUs` 分别统计排队和执行时间。尚未开始就取消的任务将执行时间记为 `-1`。`attempted` 是读取次数，`loaded` 是取得非空粗稿的次数，`missing` 是空结果次数。任务完成只表示本次已存粗稿读取结束。

`phase=deferred-construction-cooldown` 合并相同原因的冷却窗口，累计 100 个实际冷却刻或遇到原因切换、恢复选块、队列排空、世界清理时输出。`scheduledTicks` 是安排的冷却刻数，`observedTicks` 是实际经过的冷却刻数。`skippedNewBatchTicks` 记录跳过新一轮选块，`resumeAttemptTicks` 记录尝试续跑已有切片，`skippedWithoutResumeTicks` 记录本服务既跳过选块又没有续跑切片的刻数。最后一项的范围仅为延迟施工服务，判断服务器空闲仍需整刻数据。

冷却原因包括 `waiting-loaded-chunks`、`no-buildable-chunk`、`slice-pending`、`unsettled-construction` 和 `batch-interval`。`pendingStart` / `pending` 保留待办变化，`waitingProbes` 统计选块时遇到未加载区块的探测次数，同一区块可被多次探测。这些日志观察既有队列节奏，调度调整依 R10 实际等待和施工阶段数据决定。

续跑时区块已卸载会记录一次 `phase=deferred-construction-resume event=unloaded` 并释放对应游标，待办仍保留供后续重试。实际落块量继续由施工回填日志确认。

---

## 3. 跨模组动态让路（`RuntimeLoadPolicy`）

通过 `LoadSignalBridge` 聚合所有外部模组注册的负载信号：
- 当玩家快速移动、进行交互或 `Chunky AutoGen` 处于独占预生成阶段时，自动收缩 `recommendedWorkers` 与规划道数（`recommendedLanes`），或暂停辅助后台生成。
- **手绘优先例外**：玩家手动提交的路线（`PlayerRoutePriority`）在 `playerRoutePriorityHardLimitMinutes`（默认 `10` 分钟）内可豁免部分暂停原因（默认豁免 `PLAYER_INTERACTION, RECOVERY, PLAYER_TRAVEL`），但仍受 `CHUNKY` 与 `SYSTEM_PRESSURE` 约束。

---

## 4. 按需性能诊断开关（JVM 系统属性）

下列开关默认全部关闭，可在排查性能热点时通过 JVM `-D` 参数启用，并配合 `scripts/evidence/summarize_backfill_timings.py` 汇总分位数：

| JVM 参数 | 作用 |
| --- | --- |
| `-Droadweaver.roadFlowDiagnostics=on` | 输出全链路阶段，并记录已存路线预热排队、执行、终态及延迟施工冷却汇总。 |
| `-Droadweaver.draftTimings=true` | 输出各路首次求解、草稿复用原因及补采统计。 |
| `-Droadweaver.structureStartTimings=true` | 开局默认记录原生起点解析累计耗时最高的 5 组。开启后逐组记录候选、唯一原生区块、生成调用和耗时，工作线程耗时可叠加。 |
| `-Droadweaver.serverTickTimings=on` | 每 200 刻及停服时输出服务端完整 Tick 的 P50/P95/P99/Max 与超 `50ms` 刻数。 |
| `-Droadweaver.deferredChunkTimings=on` | 输出延迟区块回填及暂停/续跑耗时。 |
| `-Droadweaver.constructionPhaseTimings=on` | 输出区块施工各事务阶段耗时与 `waitUs`。 |
| `-Droadweaver.constructionLedgerTimings=on` | 输出 v3 施工台账收集、排序、序列化与写盘耗时。 |
| `-Dplaincraft.structureScanOverlap=true` | 诊断对照道路与长城实际解析的结构起点重叠。 |
