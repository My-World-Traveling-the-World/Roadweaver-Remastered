# 寻路、纵坡与桥隧算法

本文档概述 RoadWeaver Remastered 当前生产管线中使用的核心几何与优化算法。

---

## 1. 宏观路网拓扑（`PIPELINE`）

`PlanningConfig.PlanningAlgorithm.PIPELINE` 是当前唯一的生产拓扑算法：
1. **候选边筛查**：按 `planMaxEdgeLenBlocks`（默认 `2048` 格）筛选结构间三维直线距离内的候选连接。
2. **测地代价 MST**：在采样的地形代价场上计算测地距离矩阵，构造最小生成树（MST），避免跨越天堑直连。
3. **不连通分量补连**：由 `ComponentConnector` 检查隔离连通块，在 `bridgeJoinLenBlocks`（`1536` 格）、`componentMinAngleDeg`（`35°`）与 `componentDegreeCap`（`3`）约束下补齐跨分量连接。
4. **出生点优先调度（`SpawnFirstRoutes`）** 开启 `performance.spawnFirst` 时，粗搜先排出生点四方向候选，精修前再按坡度、可施工性、共桥和借道关系排列优先路线。每轮覆盖全部待算连接。首轮收齐后统一局修、补边、合路和终验。

---

## 2. 连续中心线寻路（`BAND`）

单条连接的平面/三维粗走线由 `BandPathfinder` 驱动：

1. **Finsler 非对称代价度量（`metric` 包）**：综合正反方向坡度惩罚（`finslerGradeWeight`）、软避障势场（`finslerObstacleWeight`）、水陆差价（`biomeCostWater` vs `biomeCostOther`）、已规划走廊吸引优惠（`corridorAttractRadius` / `corridorAttractFactor`）以及硬保护掩码（结构包围盒、村庄边界、`HugeTreeReservation`）。
2. **Fast Marching 场求解（FMM）与回溯**：在粗网格（默认 `pathGridStep = 8` 格）上扩散到达时间场，结合八邻域边权回溯粗路径。
3. **自适应加密（`8 → 4 → 2 → 1`）**：粗搜与扩廊均无解时，按 `8 → 4 → 2 → 1` 逐级加密局部窗口并外扩采样，应对狭小地形通道。
4. **弹性带平滑（`band` 包，`ElasticBandSolver`）**：在方块坐标系内对回溯折线施加由 `elasticBandStiffness` 控制的弹性松弛，同时校验真实边与相邻格硬保护（含 `FlatRouteFit` 对平坦无障碍斜线的直线拟合，降低中心线锯齿与超长）。
5. **三维隧道/盘山扩展（`CoarseHeightAwarePlanner`）**：平面多次无解或遇到大高差时，在 `heightAwareStateLimit` 预算内启用分层三维搜索，允许合法折返与山地入洞候选进入精采。

---

## 3. 纵断面求坡（`TargetProfileSolver` & `TargetProfileRepair`）

粗路径经精采样（固定 CPU 精确高度）后进入纵断面定稿：

- **坡度窗口约束（`GradeCap`）**：支持三档水平里程坡限（默认 **宽松档 `LOOSE`**：每 `7` 格水平距离净高差 `<= 1` 格；`NORMAL` 为 `8` 格；`TIGHT` 为 `10` 格），并通过相邻两段高差（`maxSlopeStepPerTwoSegments`）与半砖台阶规则保证步行连续性。
- **地形策略（`TerrainProfileMode`）**：
  - `AUTO`：根据走廊山地占比（默认阈值 `0.30`）与水域占比（默认阈值 `0.25`）自动偏向隧道、桥梁或常规地表。
  - `TUNNEL_FIRST` / `BRIDGE_FIRST` / `LIGHT_CUT`：分别偏向隧道、放宽架桥或收紧表面挖填。
- **双求解器与局部恢复**：
  - 默认使用 `LEGACY` 连续纵断面求坡与 `TargetProfileRepair`（支持 `-Droadweaver.profileSolver=dp` 切换动态规划 `DP` 求解器）。
  - 遇到高差锁高或山体阻挡时，由 `ProfileRecoverySession`、`PinnedMountainDetour` 与 `MountainViaduct` 按局部窗口尝试绕山、盘山折返（U 形弯配干谷桥）或长坡许可交接；所有拒绝样本自动录制 v2 诊断快照供离线重放。

同一整路候选的恢复阶段共享首次恢复的墙钟截止时间，复用 `gradeRepairWindowBudgetMillis`，默认 20 秒。多个窗口和嵌套求坡沿用剩余时间，搜索按检查点响应截止时间。

少量短坡可以超过目标平缓度。每条候选最多三处，每处位于两个目标坡窗内且缺额不超过两格。求解器仍使用原来的挖填、覆土、桥面和固定路口边界，相邻站实际步差保持一格以内。多个短坡联合通过后登记局部许可，后续定稿沿实际站序继承。

已有完整高程的道路在后处理仍有路幅争用且局修无解时，将冲突邻域作为 `PROTECTED_GAP` 保留，其余路段继续交付。首稿尚无可用高程时的分段缺口回退仍在任务清单中。

---

## 4. 跨越分类与终态验收

定稿阶段（`PathSpanExtractor`、`BridgeSegmentPlannerNew`、`TunnelSectionConstruction`、`FinalRoadStructureValidator`）将连续站点划分为物理工段：

1. **涵洞（`CULVERT`）**：满足 `culvertEnabled`、连续湿站 `<= culvertMaxStations`（`6`）且水深 `<= culvertMaxWaterDepth`（`2`）。
2. **短跨（`SHORT_CROSSING`）**：水平宽度 `<= shortCrossingMaxWidthBlocks`（`12` 格）的窄河或深度达到 `dryDepressionBridgeDepth`（`6` 格）的干洼地。
3. **桥梁（`BRIDGE`）**：水深 `>= minWaterDepth` 的较宽水域；相隔小于 `mergeGap`（`8` 格）的桥段自动合并；长度超过 `96` 格施加平面正弦曲线；可按 `bridge.shareRadius`（🧪 实验性）在粗规划期协商共享过河点。
4. **隧道与半开放断面（`TUNNEL`）**：
   - 露天铺面任意列下挖超过 `10` 格（`MAX_OPEN_CUT_DEPTH`）时，优先转为隧道或绕行。
   - 陆上隧道需满足 `tunnelMinRun`（`3` 站）与 `mountainOverburdenBlocks`（`8` 格覆土），并在洞内启用 `tunnelDrySeal` 干封防水。
   - 山侧岩体充足而临崖干燥开放的区段可定稿为 **山腰半开放断面**。
   - 跨海/过水隧道需开启 `roadAppearance.tunnelEnabled` 并按 `oceanUnderseaChance` 判定。
5. **保护终验与绕行**：核对全幅路肩、净空、流体（如洞口/侧邻岩浆旁路）与建筑保护，确认撞墙（`GreatWallRoadGuard`）或无法绕开的建筑列时，将对应区段标记为 `PROTECTED_GAP` 并保留安全施工段。
