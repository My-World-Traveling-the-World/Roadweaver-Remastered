# 模组兼容性说明

---

## 1. 云游四海系列与结构保护模组

### Streams Reflowing（河流）
- **状态**：✅ 已深度兼容
- **机制**：
  - 开局由 `RoadRiverStartupProbe` 轮询本存档的 `RiverPlanApi.startup(world)`，等待阶段进入 `COMPLETE` 或 `DISABLED`（若进入 `FAILED`/`STOPPED` 则中止道路启动）。
  - 通过 `StreamsPlanContractAccess`（实现 `StreamsPlanAccess`）读取河道、走廊与湖泊规划水位与河床高度，无需反射内部数据类。
  - 道路顶层施工特征注册在 `dev.streamsreflowing.compat.roadweaver.RoadWeaverPathFeature` 包名下，避免被河流模组的通用植被否决误拦。

### PlainCraft Great Wall（万里长城）
- **状态**：✅ 群系范围停铺与墙体保护已接线，合装实机待 R7 核验
- **机制**：
  - 开局等待 `GreatWallPrewarmCompat`（通过 `GreatWallReadinessApi`）确认长城预热与占地恢复完成。
  - 定稿按 `WallRoadApi.biomeExcludesRoad(...)` 查询实际长城群系范围，为完整路幅命中的站记录 `PROTECTED_GAP`。地形压印先粗筛，再按实际列、高度或群系范围停止压印。
  - 施工、清理、挖方、桥梁、浮标与装饰阶段通过 `GreatWallRoadGuard` → `WallRoadAdapter` 查询 `WallRoadApi.blocks(...)` / `blocksWithin(...)`，遇到墙体（含余量）自动止于墙脚或保留保护方块。
- **范围规则**：复用长城真实规划走廊的群系掩码，包含 64 格扩边及 4×4 群系单元边界。范围内道路停铺，范围外保留；修坡改线后重新补记缺口。门洞协商已按维护者要求取消。候选比较只统计群系外仍需修复的建筑断口，实际停铺跨度和未接通状态继续保留。

### Tan's Huge Trees（巨树）
- **状态**：✅ 已兼容
- **机制**：通过 `RoadWeaverApi.reserveStructure(...)` 调用 `HugeTreeReservation.reserveResult(...)`，反射读取 `Caches$TreeShape.getTreeShapeData` 并按旋转/镜像/倒伏方向投影精确树干占用列（自动过滤 `#nature_stuffs/` 与 `/rock` 模板）。寻路时获取不可变 `PlanningMask`，施工按实时占用避让并在区块完成道路特征后按区块释放（`releaseChunk`）。

---

## 2. 地图底图模组

### Diorama（推荐底图）
- **版本匹配**：`DioramaBackgroundCompat` 匹配 `0.11.\d++1.21(.1|-1.21.1)`。
- **行为**：在 H 道路地图中使用 Diorama 原生斜视视口，保留其地形、光照与迷雾。路线、结构、玩家及手绘控制点共用真实高度投影；放点读取已有地图瓦片，拖点保持原 Y 平面。地图数据由 Diorama 管理，道路屏幕只释放自己创建的视口资源。
- **手绘**：已知地形通过 Diorama 拾取，未知处暂沿用上一控制点或视口参考高度，并显示提示，玩家可继续调高。放点不主动生成未知地形。
- **地图通信**：斜视快照传输完整 XYZ，支持超过 2047 的世界高度。客户端与服务端须同时使用本批道路包，地图请求、快照、分片和增量使用 `_surface_3d` 通道，搜索响应使用 `_3d` 通道。
- **路线显示** 桥梁使用金色描边实线，隧道使用淡紫虚线。半格脚面从施工铺面与桥头踏步读取，缩放、增量及分包保持高度和线型边界。自然路和随机混合用材显示计划半砖方案，实际整砖用材可能产生半格差异。
- **地形遮挡** 通过公开 `MapLevel.surfaces` 异步取得详细瓦片的表面深度。只合并可见道路经过的像素范围，不同步扫描世界。详细深度尚未就绪、仅有概览或地图未知时保留线条。底图没有深度时整段绘制，不逐像素检查。
- **验证范围** 投影、施工铺面、分包、半格、短跨线型、虚线连续性、负瓦片和遮挡裁剪已有离线回归。实际画面、GUI 缩放、表面缓存峰值和手绘操作继续列入 R7。

### Xaero's World Map
- **模组 ID**：`xaeroworldmap`
- **行为**：`XaeroMapBackgroundRenderer` 在检测到已安装且存在可用 `WorldMapSession` 时，通过反射借用其 `GuiMap` 单帧相机渲染作为 H 地图底图，渲染结束后恢复静态状态字段；若反射绑定或版本不匹配，则自动静默降级为普通道路叠加图。

---

## 3. 性能与世界预生成模组

### Chunky AutoGen / HyperSpeed
- **扩区预检**。`RoadPlanningReadinessIndex` 按 32×32 区块接收请求。首次请求可与相邻请求组成完整 2×2 或一排最多 4 个区域，单边留 32 区块接边。各区按自己的候选窗口选边并裁剪，共享预测和重复连接的求解。每个区域独立检查草稿、等待河流补采并提交覆盖，失败时按单区重试。
- **沿线复核**。AutoGen 0.7.50 通过公共 API 1.4.0 的 `CorridorPlanning` 在区域预检前按长城或巨构实际区块清单预热河网。预检后分段检查两侧村庄，向已有路网或邻村补接。长城同侧选点。可行草稿提交至生成队列，施工时继续执行结构和群系保护。
- **按区补采**。`ReadinessPathCache` 按路线版本保存各区站点，包含绕回本区的各段。仅本区去重后的 XZ 坐标进入河流预热，各点仍查询 64 格邻域。开局预热顺序为河流 → 长城 → 道路，Chunky 扩区使用已规划道路补采周边河流。
- **机制**：外部模组通过 `RoadLoadSignalsRegistry` 注册 `RoadLoadSignals`（含旧身份 `"chunky-autogen"`、`"hyperspeed"`，也支持任意自定义 `ownerId` 参与统一投票）。
- **协同动作**：
  - `LoadSignalBridge.RuntimeSignals` 汇总所有提供方的 `shouldPauseAuxiliaryWorldgen`、`shouldPauseRoadCoordinator`、`foregroundInteraction`、`cpuProtection` 保护标记，并对推荐线程数与规划道数取最小值（保守限流）。
  - Chunky 独占预生成开始时，`ServerPlanningHooks` 触发 `RuntimeLoadPolicy.onChunkyOwnershipStarted` 释放可重建缓存；同时提供泄漏看门狗避免独占标志永久卡死。

---

## 4. 第三方地形与树木模组

- **Oh The Trees You'll Grow（OTYG）**：通过 `@Pseudo` Mixin `TreeFromStructureNBTFeatureMixin` 与 `TreeFromStructureNBTFeatureV2Mixin` 拦截在道路及保护带上生成 NBT 树木结构。
- **ReTerraForged（RTF）**：通过 `@Pseudo` Mixin `RTFTemplateFeatureMixin` 与 `RTFBushFeatureMixin` 拦截模板树与灌木覆盖道路。
- **Tectonic 等重型噪声地形**：兼容运行，模组内建有专属提示 `tip.roadweaver.loading.tectonic`；建议适当调小 `initialPlanRadiusChunks` 并启用 OpenCL 粗采样。
- **原版树木与大型植被**：通过 `TreeFeatureMixin`、`HugeMushroomFeatureMixin`、`HugeFungusFeatureMixin`、`BambooFeatureMixin`、`GenericVegetationFeatureMixin` 受 `roadAppearance.preventTreesOnRoad` 统一控制。
