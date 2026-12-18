# 世界生成与串行协调

合装云游四海系列模组时，主世界初始生成采用 **严格串行启动闸门**，杜绝多模组并发初始化导致相互覆盖水文、墙体与路网。

---

## 1. 严格串行启动顺序

`MinecraftServerMixin` 在 `MinecraftServer.prepareLevels` 头部触发 `RoadStartupGate.await(...)`：

```mermaid
sequenceDiagram
    participant MC as MinecraftServer.prepareLevels
    participant Gate as RoadStartupGate
    participant River as RoadRiverStartupProbe (Streams)
    participant Wall as GreatWallPrewarmCompat (Great Wall)
    participant Road as InitialGenManager

    MC->>Gate: 启动前置等待（仅主世界）
    loop 每 250ms 轮询
        Gate->>River: 检查当前存档 RiverPlanApi.startup(world)
    end
    River-->>Gate: COMPLETE 或 DISABLED（或未安装）
    Gate->>Wall: 检查 GreatWallReadinessApi.isReady()
    alt 长城未就绪
        Gate->>Wall: awaitPrewarmForInitialGeneration(level)
        Wall-->>Gate: 就绪 / 终态失败 / 超时
    end
    alt 河流与长城均确认就绪（或未安装）
        Gate-->>MC: 释放启动闸门
        MC->>Road: InitialGenManager.begin(level)
    else 前置失败或取消
        Gate-->>MC: 记为失败并中止初始道路启动
    end
```

### 关键保障机制（`RoadStartupGate` & `RoadRiverStartupProbe`）

1. **按存档会话隔离**：`RoadRiverStartupProbe` 锁定当前世界的 `status.session()` 编号；若等待过程中会话编号发生切换（例如跨世界串扰），立即抛出异常拒绝放行。
2. **绝不跳过未就绪河流**：即使长城未安装或已就绪，只要 `riversReady` 为 `false`，道路都会继续以 `250ms` 间隔等待，不会提前抢跑。
3. **长城等待期复核**：长城通知就绪后，`RoadStartupGate` 会再次检查 `riversReady` 与 `wallReady`，防止等长城期间世界已停止或河流失去就绪状态。
4. **默认宽限与停滞窗口**（`GreatWallPrewarmCompat`）：
   - `FIRST_READY_GRACE_MILLIS = 5_000ms`
   - `STALL_WINDOW_MILLIS = 600_000ms`（可通过 `-Droadweaver.greatwallStallWindowMillis` 调整）
   - `ABSOLUTE_CAP_MILLIS = 1_800_000ms`（可通过 `-Droadweaver.greatwallAbsoluteCapMillis` 调整）
5. **空闲线程让路**：在 `InitialGenManager.waitingForStartup()` 为 `true` 期间，`ServerPlanningHooks` 会暂停普通 Tick 调度，确保闲时任务不会抢先写出首条连接。

---

## 2. 长城只读守卫（`GreatWallRoadGuard`）的当前消费点

虽然长城预热在开局阶段已严格先于道路执行，但**道路侧对长城的占地查询目前仅覆盖施工与最终结构验证通道**，具体通道枚举（`GreatWallRoadGuard.Ch`）如下：

- `SURFACE`：路面铺装、桥面与洞口安全校验（`RoadBlockPlacer`、`SegmentPaver`、`BridgeBuilder`、`BridgeSegmentPlannerNew`、`PortalSafetyRules`）
- `CLEAR`：上方净空清理（`AboveColumnClearer`）
- `CUT`：路肩削坡、隧道清障与横断面挖方（`RoadConstructionSafety`、`RoadsideClearance`、`PortalSafetyRules`、`AboveColumnClearer`）
- `BRIDGE`：程序桥结构放置（`ProceduralBridgeConstruction`）
- `BUOY`：水面浮标放置（`BuoyBuilder`）
- `DECO`：路灯/路标/路旁装饰放置（`Decoration`、`DecorationExecutor`，使用带余量的 `blocksWithinFor(..., 3)`）
- `DENSITY`：世界生成地形压印抑制（`BeardifierMixin` 调用 `coarseBlocks(x, z)`）

> **注意**：`PlanningBlockReads` 也在施工安全检查中查询 `GreatWallRoadGuard.blocks(...)`，但**粗寻路网格（`BandPathfinder`）与开局拓扑规划目前尚未读取 `WallRoadApi`**，且 **穿墙门洞协商（`L02`）尚未实现**。
