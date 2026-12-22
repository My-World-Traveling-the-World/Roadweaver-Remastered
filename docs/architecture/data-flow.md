# 数据流设计

RoadWeaver Remastered 的单条及整网道路遵循 **“结构发现 → 地形采样 → 拓扑选边 → 连续求路 → 纵坡/跨度/保护定稿 → 分片落盘 → 分刻按区块施工 → 地图发布”** 的清晰管线。

---

## 端到端数据流

```mermaid
flowchart LR
    S["1. 结构发现与预测 (StructureDiscovery / Prediction)"] --> T["2. 粗地形采样 (CPU / OpenCL + CoarseTerrainTile)"]
    T --> G["3. 测地代价图与 MST 连边 (PIPELINE Topology + Component Join)"]
    G --> B["4. 单路连续寻路 (BandPathfinder: FMM + ElasticBand)"]
    B --> P["5. 精采样与纵坡求解 (TargetProfileSolver / Repair)"]
    P --> V["6. 跨度分类与终态保护验证 (Bridge/Culvert/Tunnel + FinalValidator)"]
    V --> D["7. 分片持久化与路口协调 (RoadShardStorage / JunctionCoordinator)"]
    D --> C["8. 跨刻分块施工 (PathFeature / LoadedChunkRoadBackfill + Ledger v3)"]
    D --> M["9. 客户端地图同步与渲染 (MapPatchService / RoadOverlayProvider)"]
```

---

## 局修、补边与施工缺口的交接

开局按河流、长城保护发布、道路严格串行。粗采样前，`SpawnFirstRoutes` 为已有出生点出口保留通向村庄的完整候选链，采样后再按坡度、可施工性和绕行质量比较。单轮质量枚举共用逐边指标缓存，共桥候选只扩展一次。四方向范围来自现有拓扑出口。

`ConfigService.useRouteWidth` 绑定实际道路宽度，嵌套窗口退出后恢复外层配置。地表局修通过 `SurfaceProfileProjection` 加密至单格，复用正式 `ConstructionContinuityInspector` 读取全部实际铺面列。纵坡投影锁住窗口端点，高程改变后重新扫描路肩，并复核新高度的障碍。不可行候选在当前搜索预算内继续尝试，隧道仍使用三维逐边约束。

局修失败后，普通内部超限站可保留为带原因的施工缺口。添加缺口会改变相邻铺面插值，因此每轮都复检实际整幅，只追加新出现的超限站。每轮至少新增一站，端点、锚点、物理跨度及最低可铺站数沿用正式施工约束。

`InitialConnectivityRepair` 按实际层高生成补边候选与预留目标。正式道路通过 `PublishedPavement.atRoadHeight` 还原两端铺面高度，正反站序和村界收口共用同一出口。成功接通原断口后跳过余下候补，避免继续采样和生成无用走廊。零高度仍表示历史拓扑未记录高程，接点检查沿用现有未知高度语义。

结构保护查询合并当前区块缓存与规划阶段确认的模板体素。就绪空缓存和部分缓存不能抹掉已确认的实体占地，模板内部空气、装饰及端点豁免继续按原规则放行。

长城保护的点查询、范围查询与逐列复核区分确认命中、确认空地和临时未知。粗筛异常继续精查，全部查询都失败时抛出可重试的 `RoadChunkPlan.Deferred`，规划统一记为 `MISSING_INPUT`，施工沿用延迟队列。装饰及浮标通道只跳过对应装饰。未知输入不能生成永久长城停铺缺口。

粗搜失败后的细化先保留 256 格搜索边距，再复用已有 640 格远端地形。`LocalRouteSearch` 在单个窗口内共享水域预查与后续搜索的已确认列，高度和临河距离可复用，路宽、坡限、洞层及候选验收各趟独立。缺列不缓存为无路，后续允许补采。未识别出冲突窗口时保留原粗稿，由正常生成入口继续复核。

冲突窗口预取与实际局部规划共用世界对齐的圆窗枚举，离网接点另按真实坐标补采。建筑局修在同一切片的多个候选阶段复用地形输入，每个候选仍单独检查约束和接纳条件。邻河板块预热在调用提供方前按 XZ 去重，依次等待河流及长城保护的正式完成信号。

水域收尾按实际站数、连接预算和无进展检查有界恢复。普通水与危险流体阶段传递已确认的缺口进展和最新拒因，剩余道路完整复验后才发布。普通水缺口先整幅批量扫描并合并连续范围，再完整复验候选。增量施工的缺口提交在后台更新供体及失去支撑的支路，并核对支路其它列上的接替供体。施工游标等待时让出当前刻，落盘并刷新当前区块计划后继续；同步世界生成入口仍按原流程执行。

已存规划路径在首个符合条件的运行期 tick 提交到 `MAP_READ` 通道。全链路诊断以世界、任务代次和预热编号关联提交、执行和终态，分别记录排队与读取耗时。世界换代或停服使旧任务以取消结束，旧任务的统计独立结案。

延迟施工每刻仍优先续跑持有的施工切片，冷却决定何时开始下一轮选块。诊断分别累计跳过选块、续跑切片和本服务空等的实际刻数，按相同原因合并输出。完成、清理和待办变化可与施工入队、首块、队列排空日志关联，字段口径见[性能说明](performance.md)。

---

## 各环节核心数据结构与流转要点

1. **配置快照隔离（`ModConfig` / `RouteScope`）**
   - 每个规划或生成任务在入口调用 `ConfigService.captureRouteSettings()` 获取只读配置副本并绑定到工作线程，保证同一条路从粗搜到定稿不会因玩家中途改菜单而出现参数撕裂。
2. **粗地形采样与会话复用（`TerrainSamplingSessions` / `CoarseTerrainTile`）**
   - 在 `COARSE_CORRIDOR`（默认）模式下，粗采样优先复用原版 preliminary surface；满足条件时通过 `OpenCLCoarseHeightBatchSampler` 批量计算并由磁盘瓦片按生成器与参数指纹隔离缓存。
   - 开局首轮粗搜与结构复核之间的草稿通过 `DeferredRouteBatch` 携带坡差、缺片与桥隧倾向交接，输入一致时免重复求解。
3. **拓扑与连接状态机（`StructureConnection` & `ConnectionStatus`）**
   - 连接在 `PLANNED → GENERATING → COMPLETED / PROTECTED_GAP / FAILED / FILTERED` 间流转，由 `WorldDataProvider` 与 `ConnectionTopologyReconciler` 维护唯一三维端点视图与原子替换。
4. **定稿产物（`RoadData`）**
   - 包含 `roadType`（人工/自然）、站位列表（`RoadSegmentPlacement`，含中心点与宽度列）、定稿高度序列（`targetY`）、跨度表（`RoadSpan`：桥、短跨、涵洞、隧道、借道、保护缺口）以及道路指纹（`fingerprint`）。
5. **施工与完工确认（`RoadWorldgenPlanCache` + `RoadConstructionLedger`）**
   - 区块加载或世界生成 feature 回调时，按 `RoadShardStorage` 索引编译当前区块的 `RoadChunkSlice` 与建造帧；施工完成后向 v3 施工台账写入 `(ChunkPos, roadFingerprint)` 结案记录，防止重进重复施工。
6. **地图增量发布（`MapPatchService`）**
   - 拓扑变更、施工缺口变化或新路提交后，按字节/计数拆包（`MapPacketSplit`）异步增量推送到拥有 `/roadweaver mapaccess` 权限的客户端。
