# 核心玩法与机制

RoadWeaver Remastered 不仅在村庄之间“拉线铺路”，而是围绕 **真实地形纵坡、跨水桥涵、穿山隧道、结构保护与玩家自定义编辑** 构建了一套完整的主世界道路系统。

---

## 1. 自动路网规划

- **生成维度**：仅在主世界（`minecraft:overworld`）运行。
- **结构发现与连接**：在 `initialPlanRadiusChunks`（默认 `128` 区块）及玩家探索触发的 `dynamicPlanRadiusChunks`（默认 `128` 区块）内扫描结构（默认白名单 `#minecraft:village`，可在配置或“结构选择界面”中增删结构 ID 或标签）。
- **连接策略**：
  - 使用 **PIPELINE（测地代价最小生成树）** 组织主网络，避免跨深渊或无意义折返。
  - 若局部拓扑存在不连通分量，在角度（`componentMinAngleDeg`，默认 `35°`）、度数（`componentDegreeCap`，默认 `3`）和跨接长度上限（`bridgeJoinLenBlocks`，默认 `1536` 格）内补连。
  - 支持在半径内**挂接既有道路**（`attachToExistingRoadRadiusBlocks`，默认 `256` 格）与**同层借道复用**，减少重复并行铺路。
- **人工道路 vs 自然道路**：
  - **人工道路（`ARTIFICIAL`）**：使用石砖、安山岩、泥砖等预设方块及半砖铺装，并按间隔生成路灯与路标。
  - **自然道路（`NATURAL`）**：根据所处生物群系匹配内置或自定义自然材料预设（如泥土径、砂砾、砂岩、雪块等），呈现更贴近地貌的林间小径或山道。

---

## 2. 坡度、半砖与山地绕行

- **坡度限制（`GradeCap`）**：开启 `slopeLimitEnabled`（默认开启）时，普通路段遵循按水平里程计算的连续坡度窗口限制（默认每 7 格水平距离允许净升降 1 格，相邻站之间高差受 `maxSlopeStepPerTwoSegments` 约束）。
- **半砖平缓过渡**：施工时自动识别台阶高差，在低侧铺设对应材质的**底半砖**，保持玩家步行与骑行时的流畅通行。
- **山体绕行与盘山**：遇到高差过大或陡峭地形时，规划器会结合 `switchbackStrength`（默认 `40`）、`mountainDetourMultiplier`（默认 `1.25`）尝试环山、之字弯盘山接坡，而不是强行“切穿悬崖”。

---

## 3. 桥梁、短跨、涵洞与浮标

遇水或深洼地时，道路会根据宽度、水深和地形政策自动选择跨越方案：

| 跨越类型 | 触发逻辑与特点 | 相关关键配置 |
| --- | --- | --- |
| **涵洞（Culvert）** | 浅水且窄的河沟（默认连续 `<= 6` 站、水深 `<= 2` 格）优先采用涵洞，保留水流通行而不截断河道。 | `culvertEnabled`、`culvertMaxStations`、`culvertMaxWaterDepth` |
| **短跨（Short Crossing）** | 宽度不超过 `shortCrossingMaxWidthBlocks`（默认 `12` 格）的窄河或深干洼地（深度达 `dryDepressionBridgeDepth`，默认 `6` 格）采用连续低跨面直跨。 | `shortCrossingMaxWidthBlocks`、`dryDepressionBridgeDepth` |
| **程序化桥梁** | 较宽水域生成带引桥坡道、桥墩（可选间距与宽度）和侧护栏的程序化桥梁，长于 `96` 格的水桥会施加柔和的平面正弦弧度（最大偏移 `5` 格）。 | `bridge.enabled`、`deckClearance`、`pierInterval`、`rampSegments` |
| **模板桥** | 使用内置多套桥梁 NBT 模板铺设，支持按桥面里程自动补加海晶灯（`lightIntervalBlocks`，默认 `16` 格）。 | `bridge.lightIntervalBlocks`、`bridge.clearHeight` |
| **深水浮标（Buoys）** | 开启 `useBuoysInstead` 或放弃建桥并开启 `useBuoysWhenSkipped` 时，按 `buoyIntervalBlocks`（默认 `32` 格）在水面放置浮标标记航线。 | `useBuoysInstead`、`useBuoysWhenSkipped`、`buoyIntervalBlocks` |
| **共桥协商（🧪 实验性）** | 多条相邻路线过水时，可在 `bridge.shareRadius`（默认 `24` 格）内尝试合并复用同一过河点与桥面。 | `bridge.shareRadius` |

---

## 4. 隧道、半开放断面与海底隧道

当道路需要穿过山体或深水海域时，系统会在可行性检查通过后转为隧道段：

- **明挖与选洞门槛**：露天铺面列最大明挖深度上限为 **`10` 格**（`RoadConstants.MAX_OPEN_CUT_DEPTH`）；任意列需要下挖超过 `10` 格时，优先规划为隧道或绕行。
- **陆上隧道（`landTunnelEnabled`）**：默认开启，允许在高地/山脊下方规划带足够覆土（`mountainOverburdenBlocks`，默认 `8` 格）与最小连续段长（`tunnelMinRun`，默认 `3` 站）的隧道。
- **隧道干封（`tunnelDrySeal`）**：默认开启，自动以衬砌包裹洞身并排除洞内积水，防止地下暗河或水体倒灌。
- **山腰半开放断面**：当路基和山体一侧岩层足够、而临崖一侧干燥开放时，系统会定稿半开放山腰断面（保留山侧衬砌与顶板，外侧保持开阔视野）。
- **水下 / 海底隧道**：需要开启 `roadAppearance.tunnelEnabled`（默认 `false`）以允许水域跨越转为隧道；跨海时按 `terrainProfile.oceanUnderseaChance`（默认 `0.50`）概率尝试海底隧道并校验洞身覆土与两端引道。
- **路面突起削平（`bumpCutEnabled`）**：对于非完整山体、占地列比例不超过 `bumpCutMaxColumnRatio`（默认 `0.5`）且高度不超过 `bumpCutMaxBlocks`（默认 `5` 格）的孤立小突起，自动削平以减少不必要的隧道化。

---

## 5. 路旁设施、聚落与结构避让

- **路灯与路标**：沿人工道路按 `lampInterval`（默认 `32` 站）布置路灯；路口与分叉处放置路标（`roadSignsEnabled`，默认开启），显示前往下一结构或海边/旅行提示文本。
- **路旁小型结构（`roadsideStructure`）**：沿道路按小型（`8` 格）、中型（`12` 格）、大型（`16` 格）离路偏移生成路旁营地、亭台、墓碑等小型结构（每条路默认最多 `3` 个）。
- **路旁村庄（`roadsideVillage`）**：在满足最小路段数（默认 `32` 段）、地形平整度（高差 `<= 4` 格、局部坡度 `<= 4` 格）与离路缓冲（默认 `6` 格）的区段，按 `spawnChance`（默认 `0.3`）在弯道/路段旁生成小型聚落。
- **结构保护与树木抑制**：
  - 道路始终避让已验证的受保护结构（并加上 `villageRoadOffset` / `otherStructureRoadOffset` 缓冲）。若确实无法绕开，受阻路段会在路网中记为 `PROTECTED_GAP`（保护缺口），跳过该小段写块而不破坏建筑。
  - `preventTreesOnRoad`（默认开启）会在路面及上方空间阻止树木生成（含原版树、蘑菇、下界巨型菌、竹子、OTYG 与 ReTerraForged 模组树木）。

---

## 6. 进度（Advancements）

模组在主世界内置 2 项进度（由 `RoadStepAdvancements` 每 5 tick 核对玩家脚下已完工的真实路面方块）：

| 进度 ID | 名称 | 达成条件 |
| --- | --- | --- |
| `roadweaver:road_first_step_1` | **初识道路** | 踏上一段由 RoadWeaver 生成且已施工完工的道路路面（自然或人工道路均可）。 |
| `roadweaver:road_first_step_2` | **踏上铺装道路** | 踏上一段已完工的**人工铺装道路**路面。 |

---

## 7. H 道路地图与 J 键 3D 路线编辑器

- **H 道路地图（`RoadMapScreen`）**：
  - 展示全网拓扑、单路施工进度、保护缺口，并按当前可用底图自动渲染背景：**Diorama** 俯视地表快照 → **Xaero's World Map** → 内置采样底图。
  - 支持结构名称/坐标搜索、状态与类型筛选、点击传送（需权限）、以及按存档+维度+玩家 UUID 隔离的**地图私人笔记**（右键或点击结构标记添加/查看）。
- **J 键 3D 路线编辑器（`RouteWorldEditor`）**：
  - 在 3D 世界中渲染半透明控制点句柄、连线与施工范围预览，可逐点拖动 XYZ、插入中点、删除点、切换段落类型（`路 / 桥 / 隧道`），提交施工后以更高优先级预加载并铺设。
  - 预加载过程中如不愿继续等待未生成区块，可按 **`左 Ctrl + U`** 中止拉取新批次，已铺部分保留，其余转交后台回填。
