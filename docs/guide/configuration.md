# 全量配置指南

本文档依据 `ModConfig`、`ConfigService`、`PresetService`、`StructureSelectionConfig` 以及 `config/meta/*Keys.java` 中的 **全部 10 个子配置组、共 198 项持久化配置** 整理，所有键名、默认值、合法范围与缓存失效规则均与源码完全一致。

---

## 1. 配置文件路径与存储隔离

| 用途 | 存储路径 | 说明 |
| --- | --- | --- |
| **主配置文件** | `config/roadweaver/roadweaver.json` | GSON 直接按 Java 字段名持久化；缺失字段按默认值补齐；不兼容旧版废弃键会被自动忽略。 |
| **材质预设目录** | `config/roadweaver/presets/*.json` | 仅加载适用主世界（`dimensions` 为空或 `["minecraft:overworld"]`）的预设；目录为空时自动写出内置示例预设。 |
| **结构选择列表** | `config/roadweaver/structure_selection.json` | 独立保存界面勾选的启用结构、禁用结构、启用标签（默认启用 `minecraft:village`）。 |
| **客户端地图笔记** | `<world>/data/roadweaver/client-notes/<player-uuid>/notes.json` | 按存档目录、维度坐标与玩家 UUID 隔离保存的私人地图笔记。 |

---

## 2. 配置界面入口

- **入口 1（开局前）**：`单人游戏 → 创建新的世界 → 游戏标签页 → RoadWeaver 配置`（通过 `CreateWorldScreenMixin` 注入）。
- **入口 2（游戏中）**：按 **`H`** 打开道路地图 → 点击底部 Dock 最右侧 **打开配置** 齿轮按钮。
- **入口 3（可选）**：安装 ModMenu 后，在模组列表中选择 RoadWeaver，点击配置按钮。三个入口共用同一份设置，确认保存时才发布到后台任务。

### UI 分类与层级

打开设置后先看到六个常用项。完整的 198 项设置按用途分为八组，点击层级按钮可切换全部、基础、高级和专家。搜索框支持名称、说明和配置键。小窗口点左上角的分类名切换分组。滚轮、拖动滚动条或 Page Up / Page Down 可以翻页。

切换分类和缩放窗口保留草稿。每项右侧可单独复位，底部可重置整个分类或当前筛选结果。红色项需修正后再保存。结构选择和材料预设编辑器单独保存，返回设置页后只合并本次编辑的参数。

![道路设置](config-screen.png)

- `PATHFIND`（预热与规划） · `STRUCTURE`（结构与避让） · `PROFILE`（地形与坡度） · `CROSSING`（桥隧与过水）
- `BUILD`（路面与装饰） · `ROADSIDE`（路边建筑） · `PERFORMANCE`（性能与调度） · `CLIENT`（地图与界面）

在界面顶部还提供了两个子屏幕快捷入口：
- **结构与避让** 页顶部：**打开结构选择界面**（`StructureSelectionScreen`）
- **路面与装饰** 页顶部：**打开预设编辑器**（`MaterialPresetEditorScreen`）

---

## 3. 热生效、任务快照与缓存失效机制

- **原子发布与任务级快照**：菜单中修改草稿点击取消不会影响后台任务；点击保存后通过 `ConfigService.applyAndSave()` 原子写盘并发布新 `INSTANCE`。每条道路规划任务启动时通过 `captureRouteSettings()` 捕获只读快照并绑定至线程（`RouteScope`），因此**单路求解中途不会读到半修改配置**。
- **不重建既有成品**：`生成参数仅影响新规划与新施工；既有已完成的道路不会自动重铺。`
- **规划指纹与预热失效**：
  - `planningFingerprintPayload()` 包含：`structurePrediction`、`planning`、`terrainProfile`、`pathfindingCost`（**排除** `localRepairGridStep`）、`roadAppearance`、`bridge`、`roadsideStructure`、`roadsideVillage`。
  - 修改 `performance` 或 `client` 配置**不会**使预热就绪覆盖或已算规划缓存失效；调大/调小 `pathfindingCost.localRepairGridStep` 也不会触发首轮粗规划重算。
  - 修改 `roadWidth`、`slopeLimitEnabled`、`maxSlopeStepPerTwoSegments`、`surfaceCutMaxBlocks`、`surfaceFillMaxBlocks`、`terrainProfile`、核心寻路代价或桥涵关键参数时，`planningAlgorithmFingerprintPayload()` 会变化，导致旧预热就绪记录失效并在下次开局/规划时重算。

---

## 4. 全部 10 个配置组（198 项参数详解）

### 4.1 `structurePrediction`（结构预测与避让，8 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `enabled` | Boolean | `true` | — | 基础 | 启用结构预测，提前预测路线附近结构用于避让。 |
| `structureAvoidanceEnabled` | Boolean | `true` | — | 基础 | 启用结构避让，使道路避开已验证的建筑与村庄。 |
| `predictRadiusChunks` | Int | `1024` | `1..4096` 区块 | 高级 | 在路线周围预测结构的最大半径；直接影响结构解析开销。 |
| `biomePrefilter` | Boolean | `true` | — | 专家 | 结构预测器按多高度群系样本筛起点（非避让服务中已停用的固定 Y64 预筛）。 |
| `structureWhitelist` | List | `["#minecraft:village"]` | — | 高级 | 仅预测匹配 ID、通配符或 `#标签` 的结构；空列表表示不限。 |
| `structureBlacklist` | List | `[]` | — | 高级 | 预测时排除匹配结构（优先于白名单，不取消最终施工保护）。 |
| `villageRoadOffset` | Int | `60` | `0..64` 格 | 高级 | 村庄建筑与路面的额外间隙。 |
| `otherStructureRoadOffset` | Int | `15` | `0..64` 格 | 高级 | 非村庄结构（遗迹、神庙等）与路面的额外间隙。 |

---

### 4.2 `planning`（路网规划与修复策略，55 项）

#### 规划范围与拓扑连边

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `initialPlanRadiusChunks` | Int | `128` | `1..4096` 区块 | 基础 | 开局一次性规划的区块半径（`sanitize` 时若 `<=0` 回退 `64`）。 |
| `dynamicPlanEnabled` | Boolean | `true` | — | 高级 | 开局之外随玩家移动动态扩展规划新路网。 |
| `dynamicPlanRadiusChunks` | Int | `128` | `1..2048` 区块 | 高级 | 每次动态波次覆盖的区块半径。 |
| `dynamicPlanStrideChunks` | Int | `64` | `8..256` 区块 | 专家 | 动态规划触发步进，保存时自动收紧至不超过 `dynamicPlanRadiusChunks`。 |
| `terrainSamplingMode` | Enum | `COARSE_CORRIDOR` | `LEGACY_DIRECT` / `COARSE_CORRIDOR` / `FULL_REGION` | 高级 | 规划阶段地形采样策略；`FULL_REGION` 不可用时自动降级。 |
| `componentMinAngleDeg` | Double | `35.0` | `0.0..89.0` 度 | 高级 | 合并不连通分量时的夹角约束。 |
| `componentDegreeCap` | Int | `3` | `1..8` 条 | 高级 | 分量补连时单点最多新增的边数上限。 |
| `planMaxEdgeLenBlocks` | Int | `2048` | `128..16384` 格 | 高级 | 候选进入 Kruskal 前的三维端点直线距离上限。 |
| `attachToExistingRoadRadiusBlocks` | Int | `256` | `0..1024` 格 | 高级 | 失败路线或新路线在该半径内可挂接既有道路时直接接驳（`0` 关闭）。 |
| `bridgeJoinLenBlocks` | Int | `1536` | `64..16384` 格 | 高级 | 跨不连通分量补连的候选长度上限（非桥梁引道长度）。 |

#### 冲突绕行、高度修复与跨水定价

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `localConflictRadiusBlocks` | Int | `100` | `16..512` 格 | 高级 | 判定两条路并行/交叉冲突或局部修复窗口的基础半径。 |
| `structureDetourRadiusStartBlocks` | Int | `50` | `16..512` 格 | 高级 | 绕结构第一圈起始半径。 |
| `structureDetourRadiusStepBlocks` | Int | `50` | `8..128` 格 | 专家 | 绕不过去时每轮外扩步长。 |
| `structureDetourRadiusMaxBlocks` | Int | `400` | `16..1024` 格 | 高级 | 绕结构最大半径（不小于起始半径）。 |
| `lakeDetourRadiusMaxBlocks` | Int | `100` | `16..1024` 格 | 专家 | 湖泊绕行上限，超过则考虑架桥直穿。 |
| `heightTunnelThresholdBlocks` | Int | `10` | `2..32` 格 | 专家 | 约 12 格路段高差超过此值触发局部修坡；实际挖深超过 10 格规划隧道。 |
| `heightRepairContextBlocks` | Int | `50` | `16..256` 格 | 专家 | 高度修复时前后参考范围。 |
| `tunnelDepthBlocks` | Int | `12` | `4..64` 格 | 专家 | 粗规划与修复可下探的隧道埋深预算。 |
| `coarseHeightAwareEnabled` | Boolean | `true` | — | 高级 | 粗规划阶段是否按三维坡度评估代价。 |
| `terrainProfileMode` | Enum | `AUTO` | `AUTO` / `TUNNEL_FIRST` / `BRIDGE_FIRST` / `LIGHT_CUT` | 高级 | 地形策略倾向；`LIGHT_CUT` 收紧挖填而不强制偏桥/偏洞。 |
| `surfaceCutMaxBlocks` | Int | `8` | `0..10` 格 | 基础 | 粗规划过渡检查的最大下挖预算（明挖硬上限为 10 格）。 |
| `surfaceFillMaxBlocks` | Int | `2` | `0..16` 格 | 基础 | 粗规划过渡检查的最大填方预算。 |
| `dryDepressionBridgeDepth` | Int | `6` | `2..16` 格 | 专家 | 干洼地深于此值时按短桥跨越。 |
| `shortCrossingMaxWidthBlocks` | Int | `12` | `2..32` 格 | 专家 | 窄河与干沟短跨的水平最大宽度门槛。 |
| `passThroughVillageClipping` | Boolean | `true` | — | 基础 | 允许穿村裁切，保留村内连接；关闭后改为绕村。 |
| `mountainOverburdenBlocks` | Int | `8` | `2..32` 格 | 专家 | 山地隧道洞顶至少保留的覆土岩层厚度。 |
| `tunnelMinRun` | Int | `3` | `2..16` 站 | 专家 | 常规隧道最短连续站数（挖深 >10 格时短段也按隧道规划）。 |
| `switchbackStrength` | Int | `40` | `0..100` | 高级 | 陡坡之字弯强度，`0` 表示不走之字弯。 |
| `heightAwareStateLimit` | Int | `260000` | `50000..1000000` | 专家 | 高度感知搜索最大展开状态数。 |
| `samplingInFlightTimeoutMs` | Int | `3000` | `100..30000` ms | 专家 | 等待其他线程同格采样的超时上限。 |
| `autoMountainThresholdFraction` | Double | `0.30` | `0.1..0.9` | 专家 | `AUTO` 模式下偏向隧道的山地占比阈值。 |
| `autoWaterThresholdFraction` | Double | `0.25` | `0.1..0.9` | 专家 | `AUTO` 模式下偏向桥梁的水域占比阈值（若山地也达标需水域占比严格更高）。 |
| `gradeRepairWindowStateLimit` | Int | `60000` | `20000..500000` | 专家 | 单次纵断面修复窗口搜索状态上限。 |
| `gradeRepairWindowBudgetMillis` | Int | `20000` | `1000..600000` ms | 专家 | 同一整路候选的多窗口、嵌套恢复共用局修墙钟预算。 |
| `gradeRepairLengthBoundPrune` | Boolean | `true` | — | 专家 | 按剩余长度下界对纵断面修复进行可证明剪枝。 |
| `gradeRepairParallelism` | Int | `0` | `0..CPU核心数` | 专家 | 纵断面修复并行度，`0` 自动，`1` 可跨机确定性复现。 |
| `pathfindingParallelWait` | Boolean | `false` | — | 专家 | 粗寻路取消时是否保留等待线程的中断标记。 |
| `coarsePathWaitTimeoutMs` | Int | `180000` | `0` 或 `10000..1800000` ms | 专家 | 粗路径排队/搜索等待上限（`0` 不限时）。 |
| `baseWaterPenalty` | Double | `200.0` | `0..100000` | 专家 | 局部修复过水基础代价（`0` 不额外收费）。 |
| `perStationWaterPenalty` | Double | `150.0` | `0..100000` | 专家 | 局部修复每湿站增量代价。 |
| `riverProximityPenalty` | Double | `8.0` | `0..100000` | 专家 | 局部修复贴河岸惩罚（`0` 关闭）。 |
| `riverProximityRadius` | Int | `5` | `0..32` 格 | 专家 | 临河惩罚线性衰减半径。 |
| `culvertCostPerStation` | Double | `2.0` | `0..100` | 专家 | 局部修复涵洞每站代价。 |
| `landDetourFactor` | Double | `1.6` | `0.0..10.0` 倍 | 专家 | 局部修复纯陆路绕行闸门倍数（`0` 直接搜索含水候选）。 |
| `narrowWaterMaxWidth` | Int | `20` | `0..256` 格 | 专家 | 局部修复窄水计价宽度上界。 |
| `narrowWaterPerStation` | Double | `20.0` | `0..100000` | 专家 | 局部修复窄水每站代价。 |
| `wideWaterBase` | Double | `600.0` | `0..100000` | 专家 | 局部修复宽水起价。 |
| `wideWaterPerStation` | Double | `80.0` | `0..100000` | 专家 | 局部修复宽水每站代价。 |
| `maxGradeFraction` | Double | `0.5` | `0.1..0.9` | 高级 | 局部修复与粗路径过渡校验的最大坡度比例。 |
| `localRepairOnlyOnUnavoidable` | Boolean | `false` | — | 专家 | 默认尝试修复所有内部保护缺口；开启后仅修多段或长度 `>= 路宽` 的单段内部缺口。 |
| `filterUnknownEndpointInsideVillage` | Boolean | `true` | — | 高级 | 过滤落在村庄内部且归属未知的起点。 |
| `prefilterStructureStarts` | Boolean | `true` | — | 高级 | 预筛随机散布范围完全落在当前瓦片外的结构起点。 |
| `localRepairWindowClusterRadiusBlocks` | Int | `50` | `0` 或 `8..128` 格 | 专家 | 合并相邻局部修复窗口以复用采样（`0` 关闭）。 |
| `preferUnsmoothedOnProtectionGap` | Boolean | `true` | — | 专家 | 平滑路径压到受保护方块时，尝试退回未平滑候选以保住建筑。 |
| `heightAnomalyDetourMaxBlocks` | Int | `96` | `16..512` 格 | 专家 | 为躲避高度异常区尝试改线的最大窗口半径。 |

---

### 4.3 `terrainProfile`（地形挖填与绕行倍率，10 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `mountainSurfaceCutMaxBlocks` | Int | `8` | `0..10` 格 | 高级 | 山区单站最大下挖深度。 |
| `mountainSurfaceFillMaxBlocks` | Int | `1` | `0..16` 格 | 高级 | 山区单站最大填方高度。 |
| `plainSurfaceCutMaxBlocks` | Int | `5` | `0..10` 格 | 基础 | 平原单站最大下挖深度。 |
| `plainSurfaceFillMaxBlocks` | Int | `2` | `0..16` 格 | 基础 | 平原单站最大填方高度。 |
| `mountainDetourMultiplier` | Double | `1.25` | `0.25..4.0` 倍 | 专家 | 山地盘山/绕行长度预算倍率。 |
| `coastDetourMultiplier` | Double | `1.30` | `0.25..4.0` 倍 | 专家 | 海岸绕行长度预算倍率。 |
| `riverDetourMultiplier` | Double | `1.15` | `0.25..4.0` 倍 | 专家 | 河流绕行长度预算倍率。 |
| `lakeDetourMultiplier` | Double | `1.30` | `0.25..4.0` 倍 | 专家 | 湖泊绕行长度预算倍率。 |
| `oceanDetourMultiplier` | Double | `1.10` | `0.25..4.0` 倍 | 专家 | 海洋绕行长度预算倍率。 |
| `oceanUnderseaChance` | Double | `0.50` | `0.0..1.0` | 专家 | 跨海路段尝试改走海底隧道的概率（需同时开启 `roadAppearance.tunnelEnabled`）。 |

---

### 4.4 `pathfindingCost`（寻路度量与并排处理，32 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `finslerGradeWeight` | Double | `1.0` | `0.0..100.0` | 高级 | 测地拓扑与 BAND 主选线的坡度代价权重。 |
| `finslerObstacleWeight` | Double | `4.0` | `0.0..100.0` | 专家 | 主选线软避障代价权重（`0` 不取消硬保护）。 |
| `elasticBandStiffness` | Double | `1.0` | `0.01..100.0` | 专家 | 弹性带保形强度，越大越贴近回溯折线。 |
| `pathGridStep` | Int | `8` | `1..128` 格 | 基础 | 首轮粗寻路网格间距。 |
| `localRepairGridStep` | Int | `2` | `1..8` 格 | 基础 | 开局冲突局部修复网格间距（不触发首轮缓存失效）。 |
| `orthoStepCost` | Double | `1.0` | `0..1000` | 专家 | 局部修复正交步基础代价。 |
| `diagStepCost` | Double | `1.414` | `0..1000` | 专家 | 局部修复对角步基础代价。 |
| `heuristicWeight` | Double | `2.0` | `0..10` 倍 | 专家 | 局部修复搜索启发倍数。 |
| `deviationWeight` | Double | `0.0` | `0..1000` | 专家 | 局部修复偏离起终点连线惩罚。 |
| `softGradeLimit` | Double | `0.08` | `0.0..1.0` | 专家 | 桥隧经济判据软坡度阈值（`8%`）。 |
| `hardGradeLimit` | Double | `0.10` | `0.0..1.0` | 专家 | 桥隧经济判据硬坡度阈值（`10%`）。 |
| `softGradePenalty` | Double | `30.0` | `0..100000` | 专家 | 超过软坡阈值的爬升单价。 |
| `hardGradePenalty` | Double | `300.0` | `0..100000` | 专家 | 超过硬坡阈值的叠加单价。 |
| `elevationWeight` | Int | `80` | `0..1000` | 专家 | 局部修复爬升基础权重。 |
| `biomeWeight` | Int | `2` | `0..1000` | 专家 | 放大水域与非水域差价的权重（`0` 关闭）。 |
| `stabilityWeight` | Int | `30` | `0..1000` | 专家 | 局部修复地形稳定度权重。 |
| `waterDepthWeight` | Int | `160` | `0..1000` | 专家 | 水深在过水代价中的权重。 |
| `biomeCostWater` | Double | `36.0` | `-100000..100000` | 专家 | 水域选线代价。 |
| `biomeCostOther` | Double | `0.0` | `-100000..100000` | 专家 | 非水域选线代价（两项相同时不加价）。 |
| `nearWaterCost` | Int | `0` | `0..100000` | 专家 | 临水额外代价。 |
| `corridorAttractRadius` | Int | `10` | `0..64` 格 | 专家 | 靠近已规划走廊的吸引作用半径（`0` 关闭）。 |
| `corridorAttractFactor` | Double | `0.35` | `0.05..1.0` | 专家 | 走廊内步进代价折扣系数。 |
| `braidMinDirectionDot` | Double | `0.75` | `0.0..1.0` | 专家 | 判定同向并排的方向点积下限。 |
| `braidNearParallelDot` | Double | `0.90` | `0.0..1.0` | 专家 | 判定近平行重叠的点积阈值。 |
| `braidAllowParallelOverlap` | Boolean | `false` | — | 专家 | 接驳后是否允许保留近平行重叠。关闭时先尝试共用走廊，再筛除仍缠绕的候选。 |
| `braidRerouteOnOverlap` | Boolean | `true` | — | 专家 | 检测到并排重叠时尝试改道。 |
| `braidRerouteRadius` | Int | `18` | `4..64` 格 | 专家 | 改道避让禁行半径。 |
| `braidRerouteMaxLengthRatio` | Double | `1.5` | `1.05..4.0` 倍 | 专家 | 改道后允许的最大长度比。 |
| `headingFlipCost` | Double | `16.0` | `0..100000` | 专家 | 局部修复原地掉头惩罚。 |
| `headingCurveCost` | Double | `0.0` | `0..100000` | 专家 | 局部修复转向惩罚。 |
| `headingShortLegBlocks` | Double | `48.0` | `1.0..512.0` 格 | 专家 | 短腿判定距离阈值。 |
| `headingShortLegMultiplier` | Double | `3.0` | `1.0..100.0` 倍 | 专家 | 短腿段转向惩罚倍数。 |

---

### 4.5 `roadAppearance`（路面、坡限、涵洞与隧道外观，24 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `roadsEnabled` | Boolean | `true` | — | 基础 | 道路生成总开关。 |
| `allowArtificial` | Boolean | `true` | — | 基础 | 允许生成人工铺装道路。 |
| `allowNatural` | Boolean | `true` | — | 基础 | 允许生成自然土路/群系小径。 |
| `spawnCabinEnabled` | Boolean | `true` | — | 高级 | 登记出生点结构与连接节点，将出生点接入新路网。 |
| `averagingRadius` | Int | `8` | `0..64` 站 | 高级 | 高度中位数平滑窗口半径（单位为**站**）。 |
| `roadWidth` | Int | `3` | `1..15` 格（**正奇数**） | 基础 | 道路宽度；偶数在界面与 `sanitize` 时均会被调整/拒绝。 |
| `roadSignsEnabled` | Boolean | `true` | — | 高级 | 在路口与岔路放置路标牌。 |
| `lampInterval` | Int | `32` | `1..2048` 站 | 基础 | 陆路路灯间隔站数（与模板桥按格计的 `lightIntervalBlocks` 独立）。 |
| `roadClearHeight` | Int | `4` | `1..16` 格 | 高级 | 路面上方清空净空高度。 |
| `tunnelEnabled` | Boolean | `false` | — | 高级 | **仅控制水域跨越是否允许转为水下/海底隧道**；陆上隧道由 `landTunnelEnabled` 控制。 |
| `tunnelClearHeight` | Int | `5` | `2..16` 格 | 高级 | 隧道洞身净空高度。 |
| `preventTreesOnRoad` | Boolean | `true` | — | 基础 | 阻止路面及上方生成树木/大型菌类/竹子。 |
| `maxSlopeStepPerTwoSegments` | Int | `1` | `1..8` 格/两段 | 高级 | 两段之间的最大高差限制（`0` 校正为 `1`）。 |
| `slopeLimitEnabled` | Boolean | `true` | — | 基础 | 启用坡度限制与纵断面修复。 |
| `tunnelDrySeal` | Boolean | `true` | — | 高级 | 隧道干封防水衬砌并排空洞内积水。 |
| `culvertEnabled` | Boolean | `true` | — | 基础 | 允许浅窄水域使用涵洞跨越。 |
| `culvertMaxStations` | Int | `6` | `1..16` 站 | 高级 | 涵洞最大连续水站数，同时受 `planning.shortCrossingMaxWidthBlocks` 的实际水平里程约束。 |
| `culvertMaxWaterDepth` | Int | `2` | `1..4` 格 | 高级 | 涵洞最大允许水深。 |
| `slopeByArcLength` | Boolean | `false` | — | 专家 | 按实际水平弧长而非离散站数核定坡度。 |
| `forcedClearProtected` | Boolean | `true` | — | 专家 | 控制额外桥侧清障与地表、桥面凸起削平，始终保留真实保护；关闭时仍清理通行必需净空。 |
| `landTunnelEnabled` | Boolean | `true` | — | 高级 | 允许陆地高地规划隧道。 |
| `bumpCutEnabled` | Boolean | `true` | — | 高级 | 自动削平路面上的孤立小突起。 |
| `bumpCutMaxBlocks` | Int | `5` | `0..10` 格 | 高级 | 普通路、桥口和桥侧共用的可选削坡上限，更深地形交给隧道或改线。 |
| `bumpCutMaxColumnRatio` | Double | `0.5` | `0.0..1.0` | 高级 | 受影响列占比超过此比例则视为完整地形不削平。 |

---

### 4.6 `bridge`（桥梁与跨越配置，16 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `enabled` | Boolean | `true` | — | 基础 | 启用桥梁（关闭后过水改由涵洞或路基处理）。 |
| `lightIntervalBlocks` | Int | `16` | `0..2048` 格 | 基础 | 模板桥沿跨度里程布置新增海晶灯的间隔（`0` 关闭新增）。 |
| `deckClearance` | Int | `2` | `1..8` 格 | 高级 | 桥面高出水面的净空高度。 |
| `maxLengthBlocks` | Int | `0` | `0..10000` 格 | 专家 | 单桥最大长度（`0` 表示不限制），已加载水带修复也沿用本轮限长；超长候选交回后续跨越或绕行。 |
| `useBuoysInstead` | Boolean | `false` | — | 专家 | 深水区不建桥墩，改用浮标。 |
| `useBuoysWhenSkipped` | Boolean | `false` | — | 专家 | 放弃架桥时用浮标标出过河点。 |
| `buoyIntervalBlocks` | Int | `32` | `4..256` 格 | 专家 | 浮标放置间隔。 |
| `pierInterval` | Int | `6` | `3..32` 站/格 | 高级 | 程序桥按接段索引的站数布墩，模板桥按实际曲线里程的格数布墩。独立墩遇保护截停，桥面继续施工。 |
| `pierWidth` | Int | `1` | `1..3` | 高级 | 取值分别对应 `1×1`、`3×3`、`5×5` 格；水道固定单列，模板桥不缩放体素。 |
| `pierMaxHeight` | Int | `0` | `0..64` 格 | 专家 | 桥墩向下最大延伸高度（`0` 关闭独立桥墩）。 |
| `rampSegments` | Int | `4` | `0..12` 站 | 高级 | 桥头引桥过渡段数。 |
| `minWaterDepth` | Int | `1` | `1..10` 格 | 高级 | 架桥所需最小水深（`BRIDGE_FIRST` 模式下固定按 `1`）。 |
| `mergeGap` | Int | `8` | `1..32` 格 | 专家 | 相邻两段桥间距小于此值时合并为同一座桥。 |
| `shareRadius` | Int | `24` | `0..96` 格 | 专家 / 🧪 实验性 | 粗规划共享过河点搜索半径（`0` 关闭）。 |
| `clearHeight` | Int | `0` | `0..16` 格 | 高级 | 桥面上方清理高度（`0` 跟随 `tunnelClearHeight`）。 |
| `sideClear` | Int | `2` | `0..4` 格 | 高级 | 程序桥上方净空带两侧额外清理格数。 |

---

### 4.7 `performance`（线程调度、OpenCL 与显存预算，29 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `spawnFirst` | Boolean | `true` | — | 基础 | 优先调度通往首村的路线。开关两种状态都等整网保存并提交施工队列后进世界。 |
| `sharedWorkerThreads` | Int | `0` | `0..128` 线程 | 高级 | 共享工作线程池大小（`0` 按硬件自动决定）。 |
| `initialGenerationThreads` | Int | `0` | `0..128` 线程 | 高级 | 开局批量规划/生成线程数（`0` 自动）。 |
| `maxConcurrentGenerations` | Int | `3` | `1..128` 条 | 高级 | 最大同时生成路线数。 |
| `idleConcurrentGenerations` | Int | `1` | `1..128` 条 | 高级 | 游玩期后台空闲最大并发数。 |
| `playerRoutePriorityEnabled` | Boolean | `true` | — | 高级 | 允许手绘路线按豁免原因优先施工。 |
| `playerRoutePriorityExemptPauseReasons` | String | `"PLAYER_INTERACTION,RECOVERY,PLAYER_TRAVEL"` | 枚举逗号分隔 | 专家 | 手绘优先可豁免的暂停原因；界面支持勾选 `PLAYER_INTERACTION` / `RECOVERY` / `PLAYER_TRAVEL` / `CHUNKY` / `SYSTEM_PRESSURE`。 |
| `playerRoutePriorityMaxThreads` | Int | `0` | `0..128` 线程 | 专家 | 手绘优先施工线程上限（`0` 自动）。 |
| `playerRoutePriorityHardLimitMinutes` | Int | `10` | `0..MAX_INT` 分钟 | 专家 | 手绘优先最长持续时间（`0` 不限时）。 |
| `threadDutyCycle` | Int | `50` | `1..100` % | 高级 | 工作线程占空比。 |
| `idleGenerationEnabled` | Boolean | `false` | — | 高级 | 允许后台空闲主动领取常规待建边（开局预热和手绘施工独立调度）。 |
| `idleThreadDutyCycle` | Int | `20` | `1..100` % | 高级 | 空闲生成线程占空比。 |
| `openclCoarseSamplingEnabled` | Boolean | `true` | — | 高级 | 允许粗高度批次使用 OpenCL。关闭时直接用 Java CPU。精确采样固定使用 CPU。 |
| `openclDevicePreference` | String | `"AUTO"` | `AUTO` / `GPU` / `CPU` | 专家 | `AUTO` 优先查找支持双精度的 GPU，独立安装时还可尝试 OpenCL CPU。`GPU` 只尝试 GPU。`CPU` 直接使用 Java 采样器。 |
| `openclMinSamples` | Int | `1024` | `0..1100000` 样本 | 专家 | 低于此样本量时直接走 CPU，避免 GPU 调度开销得不偿失。 |
| `openclValidateSamples` | Boolean | `false` | — | 专家 | 开启后逐点比对 GPU 与 CPU 采样结果（仅排查问题时使用，极慢）。 |
| `openclCoarseGpuConcurrencyCap` | Int | `0` | `0..16` | 专家 | GPU 粗采样并发上限（`0` 交运行策略决定）。 |
| `runtimeCoarseUseCpuInGameplay` | Boolean | `true` | — | 高级 | 普通游玩时出现前台压力就切回 CPU 粗采样，为游戏渲染让路。 |
| `runtimeCoarseMaxThreads` | Int | `2` | `0..16` 线程 | 高级 | 游玩期粗采样最大线程数。 |
| `runtimeCoarseMinThreads` | Int | `1` | `1..16` 线程 | 高级 | 游玩期粗采样最小保留线程数。 |
| `runtimeCoarseGpuMinIntervalMs` | Int | `1500` | `0..60000` ms | 专家 | 游玩期两次 GPU 粗采样最小间隔。 |
| `runtimeCoarseGpuActiveMinIntervalMs` | Int | `1500` | `0..60000` ms | 专家 | 有待生成任务时 GPU 采样最小间隔。 |
| `pauseCoarseGpuWhileMapOpen` | Boolean | `true` | — | 高级 | 打开 H 道路地图界面时暂停 GPU 粗采样。 |
| `pauseCoarseGpuWhileGuiOpen` | Boolean | `true` | — | 高级 | 打开任意其他 GUI 界面时暂停 GPU 粗采样。 |
| `gameplayThreadCap` | Int | `2` | `0..16` 线程 | 高级 | 游玩期间道路生成线程上限。 |
| `coarseHeightBandCount` | Int | `4` | `1..64` 段 | 专家 | 游玩期粗采样分带检查让路数（开局与 Chunky 独占强制单带）。 |
| `runtimeRoadCompletionMinIntervalMs` | Int | `1500` | `0..60000` ms | 专家 | 两次触发道路完成回调的最小间隔。 |
| `gpuBudgetFreeFraction` | Double | `0.70` | `0.01..1.0` | 专家 | OpenCL 允许使用的空闲显存比例。 |
| `gpuBudgetHardCapMiB` | Int | `4096` | `0..65536` MiB | 专家 | OpenCL 显存预算硬上限。 |

PlainCraft AutoTune 的 CPU 模式或 JVM 参数 `-Dplaincraft.autotune.openclAllowed=false` 会让道路直接使用 Java CPU，包括开局和 Chunky 预热。允许加速时，道路按上表设置选设备，多显卡优先独显。AutoTune 自动模式会跳过共享内存、已知容量不超过 3 GiB 或型号受限的显卡。显卡优先模式允许尝试这些设备。找不到匹配显卡、运行库加载失败或内核执行失败时，本轮世界切回 Java CPU，重新打开世界后再检测。

---

### 4.8 `roadsideStructure`（路旁小型结构，5 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `enabled` | Boolean | `true` | — | 高级 | 沿路生成小型路旁建筑（营地、墓碑、亭台等）。 |
| `maxStructuresPerRoad` | Int | `3` | `0..20` 个 | 高级 | 单条道路最多生成的路旁小型结构数量。 |
| `smallStructureOffset` | Int | `8` | `1..64` 格 | 高级 | 小型结构离路面中心线偏移。 |
| `mediumStructureOffset` | Int | `12` | `1..64` 格 | 高级 | 中型结构离路面偏移。 |
| `largeStructureOffset` | Int | `16` | `1..64` 格 | 高级 | 大型结构离路面偏移。 |

---

### 4.9 `roadsideVillage`（路旁村庄，15 项）

| JSON 键名 | 类型 | 默认值 | 范围 / 单位 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `enabled` | Boolean | `true` | — | 高级 | 沿较长道路生成小型路旁村庄。 |
| `maxVillagesPerRoad` | Int | `6` | `0..8` 个 | 高级 | 单条路最多生成村落数。 |
| `minRoadSegments` | Int | `32` | `32..512` 段 | 高级 | 道路短于此站段数时不生成村庄。 |
| `windowSegments` | Int | `24` | `24..256` 段 | 高级 | 沿路搜索可建村位置的窗口宽度。 |
| `targetNodeCountMin` | Int | `6` | `1..24` 个 | 高级 | 村庄最少包含的建筑节点数。 |
| `targetNodeCountMax` | Int | `14` | `1..24` 个 | 高级 | 村庄最多包含的建筑节点数。 |
| `maxHeightDiff` | Int | `4` | `0..12` 格 | 高级 | 村址允许的最大地形高差。 |
| `maxLocalSlope` | Int | `4` | `0..8` 格 | 高级 | 村址允许的最大局部坡度。 |
| `minCurveAngle` | Double | `0.0` | `0.0..180.0` 度 | 专家 | 优先选址的最小弯角。 |
| `maxCurveAngle` | Double | `70.0` | `0.0..180.0` 度 | 专家 | 允许建村的最大弯角。 |
| `roadBufferBlocks` | Int | `6` | `4..64` 格 | 高级 | 村庄建筑与路面的最小缓冲距离。 |
| `buildingGapInterval` | Int | `3` | `2..8` 格 | 高级 | 村内建筑间隔。 |
| `maxStepHeight` | Int | `3` | `1..6` 格 | 高级 | 建筑地基单级台阶最大落差。 |
| `maxDistanceFromCenter` | Int | `96` | `16..128` 格 | 高级 | 建筑距村中心最远距离。 |
| `spawnChance` | Double | `0.3` | `0.0..1.0` | 高级 | 满足条件时生成村庄的概率。 |

---

### 4.10 `client`（纯客户端显示开关，4 项）

| JSON 键名 | 类型 | 默认值 | 范围 | 层级 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `loadingTipsEnabled` | Boolean | `true` | — | 基础 | 世界生成期间在加载画面显示提示语。 |
| `loadingProgressEnabled` | Boolean | `true` | — | 基础 | 世界生成期间显示进度条与当前阶段文字。 |
| `routeEditorHudEnabled` | Boolean | `true` | — | 高级 | 在 3D 路线编辑模式中默认开启左侧操作 HUD。 |
| `mapEndpointMarkersEnabled` | Boolean | `false` | — | 高级 | 在 H 道路地图上显示连接端点标记（也可通过地图底部 Dock 按钮切换）。 |

---

## 5. 内置材料预设与推荐场景调参配方

### 5.1 内置材料预设（`SamplePresets`）

首次运行当 `config/roadweaver/presets/` 为空时，自动生成内置示例预设：
- **人工道路（`ARTIFICIAL`）**：`stone_street`（石砖 + 磨制安山岩）、`mud_road`（泥砖 + 泥坯）、`aged_stone`（石砖 + 苔石砖 + 裂纹石砖）。
- **自然道路（`NATURAL`）**：按群系自动匹配（含平原、森林、桦木林、黑森林、樱花林、针叶林、积雪群系、风袭山地、沙漠、恶地、丛林、沼泽、红树林沼泽、热带草原、海滩、河流、蘑菇岛等数十种原版群系预设）。

### 5.2 推荐场景配置配方

> 说明：以下为推荐的 `roadweaver.json` 调优组合（非菜单内置一键按钮），可根据整合包与硬件按需套用：

- **轻量快速进服（低配 / 大型地形整合包）**：
  - `planning.initialPlanRadiusChunks`: `64`
  - `performance.spawnFirst`: `true`
  - `structurePrediction.predictRadiusChunks`: `512`
  - `performance.idleGenerationEnabled`: `false`
- **平缓骑行 / 马车友好型主路**：
  - `roadAppearance.roadWidth`: `5`
  - `roadAppearance.slopeLimitEnabled`: `true`
  - `roadAppearance.maxSlopeStepPerTwoSegments`: `1`
  - `roadAppearance.landTunnelEnabled`: `true`
- **群岛 / 海洋偏重探索**：
  - `roadAppearance.tunnelEnabled`: `true`（解锁跨海/水下隧道转换）
  - `terrainProfile.oceanUnderseaChance`: `0.65`
  - `bridge.maxLengthBlocks`: `256`（超长海峡转向海底隧道或浮标）
