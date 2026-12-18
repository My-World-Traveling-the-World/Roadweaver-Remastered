# 代码结构导航

---

## 1. 仓库根目录

| 路径 | 说明 |
| --- | --- |
| `common/` | 跨平台核心逻辑、算法、配置、持久化、UI 与离线回归套件 |
| `fabric/` | Fabric 入口、Mixin、网络注册、Cloth Config 适配器、Diorama 兼容与 GameTest |
| `gradle/` | 补充构建脚本（`separate-road-api.gradle`、`windows-test-classpath.gradle`） |
| `scripts/` | 源码行数守卫（`audit/`）、旧契约校验（`parity/`）、日志汇总（`evidence/`）与微基准（`benchmarks/`） |
| `.github/` | CI 工作流（`contract-check.yml`）与 Issue/PR 模板 |
| `docs/` | 玩家指南、联动、架构、开发文档及历史对照/归档 |

---

## 2. `common` 模块包导航（`net.shiroha233.roadweaver.*`）

| 包路径 | 核心职责与代表类 |
| --- | --- |
| `apiimpl` | 外置 API 后端实现（`ApiBackendImpl`、`LoadSignalBridge`） |
| `config` / `config.meta` / `config.sub` / `config.structure` | 10 个子配置（`ModConfig`、`ConfigService`）、198 项元数据表（`ConfigKeyTable`）、材质预设（`PresetService`）、结构选择（`StructureSelectionConfig`） |
| `core.constants` / `core.model` | 全局常量（`RoadConstants`、`GradeCap`）与不可变领域模型（`RoadData`、`StructureConnection`、`RoadSpan`） |
| `compat` | 第三方前置隔离适配器（`RoadStartupGate`、`RoadRiverStartupProbe`、`GreatWallPrewarmCompat`、`GreatWallRoadGuard`、`WallRoadAdapter`、`StreamsPlanContractAccess`） |
| `planning` / `topology` / `search` | 宏观路网拓扑（`ComponentConnector`）、结构验证、就绪度索引（`RoadPlanningReadinessIndex`）、规划与缓存复用 |
| `metric` / `band` / `pipeline` / `solverbridge` | Finsler 度量、FMM 场求解、弹性带平滑（`ElasticBandSolver`）、场求解接入（`BandPathfinder`、`InitialBandSolveReuse`） |
| `pathfinding` / `pathfinding.sampling.opencl` | 粗/精高度采样、CPU 批量采样与 OpenCL GPU 批量采样器（`OpenCLCoarseHeightBatchSampler`） |
| `pathlogic` / `postprocess` | 纵坡求解与修复（`TargetProfileRepair`）、桥涵隧道提取与施工掩码、终态结构/流体校验（`FinalRoadStructureValidator`）、巨树预留（`HugeTreeReservation`） |
| `generation` / `runtime` | 开局编排（`InitialGenManager`）、远端续建、空闲生成、跨刻回填（`LoadedChunkRoadBackfill`）、线程池与运行负载策略（`RuntimeLoadPolicy`） |
| `persistence` | 分片道路存储（`RoadShardStorage`）、v3 施工台账（`RoadConstructionLedger`）、结构/连接分页（`StructureFileStorage`）、断点存储 |
| `worldgen.road` / `decoration` / `structures` | `PathFeature`、施工切片（`RoadWorldgenPlanCache`）、路灯/路标、路旁建筑与村庄模板放置、道路进度（`RoadStepAdvancements`） |
| `route` | 手绘路线数据模型、平滑、路段映射、补丁修改与区块预加载（`RouteChunkPreloader`） |
| `map` / `command` | 地图权限服务（`MapAccessService`）、`/roadweaver mapaccess` 命令（`MapAccessCommand`）、地图切片与补丁同步 |
| `client.map` / `client.route.editor` / `client.config` | H 道路地图界面（`RoadMapScreen`）、Xaero 底图渲染（`XaeroMapBackgroundRenderer`）、J 键 3D 路线编辑器（`RouteKeys`、`RouteWorldEditor`） |

> 此外，`common/src/main/java/dev/streamsreflowing/compat/roadweaver/RoadWeaverPathFeature.java` 为河流兼容包名垫片，不可随意迁移。

---

## 3. `fabric` 模块包导航

| 包路径 | 核心职责 |
| --- | --- |
| `net.shiroha233.roadweaver.RoadWeaver` | Fabric `ModInitializer` 主类，安装 API 后端并注册事件/命令/网络 |
| `planning.fabric.ServerPlanningHooks` | 服务端启动、停止、区块加载与每刻调度钩子 |
| `client.fabric` | `ClientInit`（注册 `H` / `J` 键与会话清理）、`MetadataConfigScreen`、`DioramaBackgroundCompat` |
| `mixin.fabric` | 服务端开局等待（`MinecraftServerMixin`）、创建世界配置按钮（`CreateWorldScreenMixin`）、树木抑制（原版 / OTYG / RTF）、地形压印抑制（`BeardifierMixin`） |
| `persistence.attachments` / `network.fabric` | Fabric 世界数据附件与网络发包封装 |
| `fabric/src/gametest` | 真实服务端世界下的 GameTest 集成测试集 |
