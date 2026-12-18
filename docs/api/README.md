# 公共 API 说明

RoadWeaver Remastered 的外部公开 API **不在本仓库内定义或打包**，而是统一托管于独立的前置仓库 **`PlainCraft-Worldgen-API`**（模组 ID：`roadweaver_api`，版本要求 `>= 1.3.0`）。

---

## 1. 架构隔离原则

为避免多模组联动时出现重复契约类、类加载器冲突或版本撕裂，本仓库通过 `gradle/separate-road-api.gradle` 强制执行以下隔离规则：

- 道路主包 **不收录** `net.shiroha233.roadweaver.api.*` 下的任何 `.class` 文件；
- 道路主包 **不得** 在 `META-INF/jars/` 中嵌套 `roadweaver_api`；
- `fabric.mod.json` 必须显式声明 `"roadweaver_api": ">=1.3.0"` 硬依赖。

---

## 2. 本仓库的后端接线（`ApiBackendImpl`）

在 `RoadWeaver.onInitialize()` 初始化最早期，道路通过 `RoadWeaverApi.installBackend(ApiBackendImpl.INSTANCE)` 向外置契约注册后端实现，声明提供以下 4 项核心能力：

| 能力常量 | 内部实现 | 功能说明 |
| --- | --- | --- |
| `CAP_STRUCTURE_RESERVATION` | `HugeTreeReservation` | 结构/巨树占用列登记（`reserveStructure`）、查询（`isReserved`）与按区块/维度释放（`releaseChunk` / `clearReservationsForLevel`）。 |
| `CAP_PLANNING_LIFECYCLE` | `InitialGenerationEvents` | 维护外部 `PlanningLifecycleListener`（监听河流预热通知、初始生成开始/结束事件）。 |
| `CAP_PLANNING_READINESS` | `RoadPlanningReadinessIndex` | 为 Chunky AutoGen 等外部预生成协调器提供区域规划就绪状态查询（`requestRegion`、`regionState`、`progressSummary`、`setChunkyPreflightActive` 等）。 |
| `CAP_LOAD_SIGNALS` | `LoadSignalBridge` | 通过 `RoadLoadSignalsRegistry` 接收多源负载保护信号、`StreamsThreadControl`、`ChunkyRuntimeRegistry`、`CruiseSignalsRegistry` 与 `GreatWallReadinessRegistry`。 |

此外，`ApiBackendImpl` 还实现了路网编程接口：
- `registerStructureEndpoint(level, pos, structureId, autoConnect)`：在主世界登记手动结构端点并可选自动连边；
- `ensureConnection(level, from, to, generateImmediately)`：在主世界规划并可选立即阻塞生成一条连接；
- `planRegion(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ)`：异步规划指定矩形区域。

> **就绪度映射细节**：内部状态 `FAILED` 会对外映射为 `ReadinessState.UNKNOWN`（按不阻塞处理）而非 `BLOCKED`，防止单条困难路径失败永久卡死外部区块预生成协调器。

---

## 3. 客户端远景与地图叠图提供方

在 `RoadWeaver.onInitialize()` 初始化阶段，本仓库还向外置契约注册了两个只读数据提供方：
- **`RoadPreviewProvider`**：提供只读远景道路几何预览与真实施工完工通知，内存查询不触发精采、读盘或区块加载。
- **`RoadOverlayProvider`**：为外部三维/二维地图（消费 `RoadOverlayApi`）提供保留施工高程、桥隧跨度与保护缺口信息的不可变道路快照。

---

## 4. 兼容包名垫片（Package Shim）

本仓库在 `common/src/main/java/dev/streamsreflowing/compat/roadweaver/` 下保留了一个关键兼容类：

- **`RoadWeaverPathFeature`**（继承 `net.shiroha233.roadweaver.worldgen.road.PathFeature`）
  - **用途**：Streams Reflowing 靠 feature 类所在包名判断是否为自家/白名单兼容特征，从而将其从通用植被否决中豁免。
  - **约束**：请**勿**将此类迁移到 `net.shiroha233.*` 包下，否则合装河流时道路顶层施工会被误拦。
