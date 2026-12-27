# 生命周期管理

RoadWeaver Remastered 严格区分 **服务端世界会话**、**开局串行启动**、**运行期施工和空闲生成** 与 **客户端会话重置**，防止跨存档残留状态或异步任务越界写入已关闭的世界。

---

## 1. 服务端生命周期流转

```mermaid
stateDiagram-v2
    [*] --> ServerStarting: SERVER_STARTING
    ServerStarting --> WaitingGate: prepareLevels (主世界开局)
    WaitingGate --> InitialGen: 河流就绪，长城已发布保护或未安装
    InitialGen --> NetworkSaved: 首轮并发、局修、合路、终验和保存
    NetworkSaved --> ServerStarted: 整网施工入队，标记完成
    ServerStarted --> RuntimeLoop: END_SERVER_TICK
    RuntimeLoop --> Stopping: stopServer / 卸载世界
    Stopping --> [*]
```

### 各阶段关键动作

1. **模组初始化（`RoadWeaver.onInitialize`）**
   - 最早注入 `RoadWeaverApi.installBackend(ApiBackendImpl.INSTANCE)`，确保其他模组 `onInitialize` 时即可注册监听器与预留结构。
   - 注册分片存储变更监听器（驱动 `DeferredInitialRoadConstructionService`）、路口提交监听器（驱动 `MapPatchService`）、`RoadPreviewProvider`、`RoadOverlayProvider`、5-tick 进度检查（`RoadStepAdvancements`）、命令与网络接收器。
2. **服务端启动（`ServerPlanningHooks`）**
   - `SERVER_STARTING`：`RoadLifecycle.beginStarting()`，清理上一周目的预热、地图与施工计划缓存，初始化线程池。
   - `SERVER_STARTED`：发现已注册结构（`StructureDiscoveryService.discoverFromLevel`）、恢复中断连接（`RoadGenerationService.recoverInterrupted`）、从存储重建手绘路线意图（`RouteBuildService.rebuildRegistryFromStorage`）、恢复未完工区块队列（`DeferredInitialRoadConstructionService.recover`）。
3. **开局与串行等待（`MinecraftServerMixin` + `InitialGenManager`）**
   - 在 `prepareLevels` 头部预加载 `RoadShardStorage` 与 `RoadConstructionLedger`。
   - 调用 `RoadStartupGate.await(...)` 按 `河流 → 长城 → 道路` 顺序等待；若前置未就绪则异步挂起，通过 `InitialGenManager.reserveStartup(level)` 阻止闲时任务抢跑。
   - 闸门释放后，若检查点存在未完成阶段（`InitialGenerationCheckpointStore`），自动复用已落盘的粗地形瓦片、结构扫描瓦片与已完成连接，从断点续接；同时把崩溃残留的 `GENERATING` 边降级为 `PLANNED`。
   - `prepareLevels` 的前置条件若异步完成，返回前仍会泵送服务端任务，等待道路工作回到本服线程。出生点优先只影响全网内的提交顺序。分片刷盘、既有和新建道路的施工区块全部入队后，写入完成检查点。实际落块按已加载区块分批执行。
4. **运行期 Tick 循环（`ServerPlanningHooks`）**
   - `END_SERVER_TICK`：观测玩家活动与 `RuntimeLoadPolicy`（包含 Chunky 独占检测与泄漏看门狗）。
   - 无玩家且非 Chunky/开局状态时自动暂停过剩后台任务（`setRuntimePausedForDimension`）。
   - 推进空闲道路生成（`IdleRoadGenerationService`）、延迟跨刻施工队列（`DeferredInitialRoadConstructionService`）与单路任务执行器（`RoadTaskExecutor`）。
5. **停服与取消（`RoadLifecycle` / `RoadStartupGate.cancelPending`）**
   - 停服时立刻取消仍在等待的前置闸门与在途工作，清空计时与临时运行时状态，并刷盘施工台账。

---

## 2. 客户端会话生命周期（`ClientInit`）

- **`JOIN`**：重置 `ClientMapAccessGuard`、绑定当前世界地图快照缓存、加载玩家私人地图笔记（`ClientMapNotes`）、清空跨世界手绘编辑器撤销栈（`RouteWorldEditor.reset()`）、载入存档 `routes.json` 并（单人模式下）重建服务端手绘意图登记表。
- **`END_CLIENT_TICK`**：同步 GUI/地图暂停信号至 `RuntimeLoadPolicy`；无论是否在地图界面均运行手绘草稿自动保存（`tickAutoSave`）；不在地图界面时处理 `J` 键、`H` 键与编辑器动作键（非编辑模式时主动 drain 动作键防止 `clickCount` 积压误触）。
- **`DISCONNECT`**：落盘手绘草稿与排队写盘（`RouteStorage.flushQueuedWrites()`），彻底清理编辑器状态、弱引用维度注册表、预加载标记、优先模式状态与笔记缓存，保证切存档零污染。
