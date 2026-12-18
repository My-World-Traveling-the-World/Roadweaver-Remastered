# 持久化存储设计

为避免大型路网与长存档在运行期因全量重写 JSON/NBT 引发卡顿或文件损坏，RoadWeaver Remastered 全面采用 **分片存储、分页索引、原子写盘与 v3 施工台账**。

---

## 1. 世界存档目录布局

在主世界存档目录 `<world>/` 下，主要持久化文件分布如下：

| 路径 | 职责与格式 |
| --- | --- |
| `data/roadweaver/persistence/structures/minecraft_overworld/state.json` | 结构与连接聚合主索引（小档可内联；达到阈值后自动分离结构表与连接分页）。 |
| `data/roadweaver/persistence/structures/minecraft_overworld/state.json.structures-*.json` | 分离后的结构位置与来源表（结构信息/位置/来源任一达 `256` 条触发分离，双槽交替原子写盘 + SHA-256 校验）。 |
| `data/roadweaver/persistence/structures/minecraft_overworld/state.json.connections-*.json` | 连接分页文件（连接超过 `512` 条触发分页，每页最多 512 条，单边状态更新仅重写所属页与主文件）。 |
| `data/roadweaver/persistence/...`（分片目录） | `RoadShardStorage` 按区域分片存储已定稿的 `RoadData` NBT/快照、路面指纹与区块索引。 |
| `data/roadweaver/persistence/...`（施工台账） | `RoadConstructionLedger` v3：`constructed-chunks-v3.txt`（已完工区块-指纹记录）与 `abandoned-chunks-v3.txt`（永久保护拒建记录）。 |
| `data/roadweaver/persistence/...`（路牌与路旁） | `SignTextFileStorage`（待写路牌文本分片）与 `PendingRoadsideContent`（待生成路旁内容）。 |
| `data/roadweaver/persistence/...`（断点与预热） | `InitialGenerationCheckpointStore`（开局阶段、范围、待建进度与就绪覆盖记录）。 |
| `data/roadweaver/persistence/...`（粗地形瓦片） | `CoarseTerrainTileFileStorage`（Schema v2，`16×16` 区块瓦片，按种子、维度、数据版本、生成器与噪声参数指纹隔离）。 |
| `data/roadweaver/persistence/...`（手绘路线） | `PlayerRouteSubmissions` / `routes.json`（玩家手绘控制点、分段类型与提交批次回执）。 |
| `data/roadweaver/client-notes/<player-uuid>/notes.json` | 客户端玩家私人地图笔记（按存档 ID + 维度 + 玩家 UUID 隔离）。 |
| `roadweaver-diagnostics/profile-failures/` | 纵断面求解失败时按维度和内容摘要去重保存的 v2 离线重放诊断快照。 |

---

## 2. 关键持久化保障机制

### 2.1 原子写入与双槽切换（`FileStorageIO` / `StructureFileStorage`）
- 重要索引与配置文件统一先写临时文件再原子替换，防止崩溃截断导致整份路网丢失。
- 大型存档下结构表与连接页采用双槽交替写盘，并在 `state.json` 中记录文件名、页序与 SHA-256；重开读盘若发现缺页或校验失败，会暂停覆盖并重试，避免损坏另一个槽位中的有效数据。

### 2.2 v3 施工台账增量追写（`RoadConstructionLedger`）
- 旧版刻末全量重写台账在千块规模以上存在写盘尖峰；v3 台账改为刻末合并追加带校验和与提交边界的批次记录。
- 异常退出后重开自动丢弃未闭合尾批；正常保存/停服时写入完整快照。
- 未知或被占用的台账状态会通过 `isAvailable()` 暂停对应施工，最多每 5 秒重试，防止在未确认完工记录时重复铺路。

### 2.3 道路指纹与原子换稿（`RoadReplacement` / `RoadShardStorage`）
- 道路更新或路口合并调整既有道路高程时，计算新 `fingerprint` 并撤销受影响区块的旧完工/拒建记录，由后续正常补建按新方案重铺；同区块内未受影响的无关道路继续保留结案状态。
