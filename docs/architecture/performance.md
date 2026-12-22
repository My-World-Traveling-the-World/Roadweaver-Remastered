# 性能优化与 OpenCL 加速

RoadWeaver Remastered 针对主世界“开局等待”、“游玩期卡顿”、“区块施工主线程尖峰”与“显存/CPU 争抢”做了系统级调度设计。

局修在单个窗口内共用水域预查和搜索的样本表。完整窗口再次搜索时复用高度与临河距离，路宽、坡限、建筑净空和水域费用仍分别计算。`[ROAD-LOCAL-TRACE]` 的 `sampleRequests` 表示本趟传给采样器的列数，`sampleReuse` 表示本窗口直接复用的列数。45 列离线夹具中，预查先读两列，首趟搜索再请求 43 列，第二趟请求为零。这些数字描述接口请求，后端本身已有世界级缓存。

`[ROAD-LOCAL-WATER]` 补充 `newColumns`，局部拼接的成功、失败日志补充 `totalPlanMs`，最终无路异常记录实际尝试数。不同接点的拼接候选仍分别求场，累计规划耗时用于区分采样准备和求解成本。整轮预热、真实区块施工和二十倍提速尚无本批实测证据。

---

## 1. OpenCL GPU 粗采样与 CPU 回退架构

### 分工边界
- **粗地形采样（`OpenCLCoarseHeightBatchSampler`）**：将世界噪声密度图（`DensityGraphProgram`）编译为 OpenCL 内核（`OpenCLCoarseHeightKernel.cl`、`OpenCLDensityGraph.cl`、`OpenCLNoise.cl`），在初始化或大范围批量采样时利用 GPU 并行计算。
- **精确地形采样**：**固定在 CPU 运行**，保证与原版 `NoiseChunk`、含水层及方块级高度逻辑 100% 一致，不提供不可靠的 GPU 开关。

### 安全守卫与自动回退
1. **样本门槛**：批次样本数小于 `openclMinSamples`（默认 `1024`）时直接走 CPU。
2. **显存预算与 Lane 并发**：读取设备空闲显存并受 `gpuBudgetFreeFraction`（`0.70`）与 `gpuBudgetHardCapMiB`（`4096 MiB`）双重约束；计算并行 lane 数时采用四舍五入边界修正（修复 `8188 MiB` 等略低于整 GiB 时的并行度腰斩问题）。
3. **游玩期防卡顿切换**：`runtimeCoarseUseCpuInGameplay` 默认开启，游玩期粗采样默认走 CPU；同时打开道路地图（`pauseCoarseGpuWhileMapOpen`）或任意 GUI（`pauseCoarseGpuWhileGuiOpen`）时立即暂停 GPU 粗采样，将显存与 GPU 时间让给渲染。
4. **单批超预算/失败回退**：任一设备不可用、内核编译不支持或单批 scratch 超预算时，自动平滑回退到 `CpuCoarseHeightBatchSampler`，不阻塞寻路流程。

---

## 2. 跨刻分块施工预算与后台预备

- **4ms 软预算 + 单刻 8 区块上限**（`ConstructionTimeBudget` / `LoadedChunkRoadBackfill`）：
  - 主世界自动回填、玩家附近补建、延迟队列与手绘路线施工共用主线程时间预算（默认 `4_000_000 ns = 4 ms`）与单刻上限，在完整站之间让出主线程，下一刻从 `ConstructionTransactionCursor` 断点续铺。
  - **注意**：`4ms` 为**操作完成后的软预算检查**，单个耗时较高的首用计划编译、结构查询或大型装饰件仍可能超出 4ms。
- **后台施工计划预热（`RoadConstructionPrewarm`）**：
  - 将冷区块的施工计划编译、不可变建造帧与跨度掩码提前移至后台线程池（单会话最多 `8` 项在途工作），减少主线程首次回填卡顿；当计划版本、配置或世界会话改变时自动作废。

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
| `-Droadweaver.draftTimings=true` | 输出各路首次求解、草稿复用原因及补采统计。 |
| `-Droadweaver.structureStartTimings=true` | 输出分结构集起点解析量与耗时。 |
| `-Droadweaver.serverTickTimings=on` | 每 200 刻及停服时输出服务端完整 Tick 的 P50/P95/P99/Max 与超 `50ms` 刻数。 |
| `-Droadweaver.deferredChunkTimings=on` | 输出延迟区块回填及暂停/续跑耗时。 |
| `-Droadweaver.constructionPhaseTimings=on` | 输出区块施工各事务阶段耗时与 `waitUs`。 |
| `-Droadweaver.constructionLedgerTimings=on` | 输出 v3 施工台账收集、排序、序列化与写盘耗时。 |
| `-Dplaincraft.structureScanOverlap=true` | 诊断对照道路与长城实际解析的结构起点重叠。 |
