# 常见问题（FAQ）

---

## 安装与界面入口

### Q1：为什么在 ModMenu 里找不到 RoadWeaver 的配置按钮？
这是当前版本的已知状态：`fabric.mod.json` 尚未注册 `modmenu` 入口（见 [已知问题](../maintenance/known-issues.md)）。你可以通过以下两个入口打开完整配置界面：
1. **创建世界界面 → 游戏标签页 → RoadWeaver 配置**
2. 进入世界后按 **`H`** 打开道路地图 → 点击底部 Dock 最右侧的 **打开配置**（齿轮图标）

### Q2：必须单独安装 `PlainCraft Worldgen API`（`roadweaver_api`）吗？
**是的**。`fabric.mod.json` 声明了 `"roadweaver_api": ">=1.3.0"` 硬依赖，且构建脚本通过 `separate-road-api.gradle` 禁止将 API 类打入道路主包。请从 [PlainCraft-Worldgen-API Releases](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API/releases) 下载并放入 `mods/`。

---

## 地图与快捷键

### Q3：开启手绘编辑后，地图无法拖动或滚轮缩放怎么办？
这是为了防止误触而设计的 **编辑修饰符闸门**：
- **不按 `左 Ctrl`** 时：左键拖动平移地图、滚轮缩放视野、世界内正常行走/挖掘。
- **按住 `左 Ctrl`** 时：地图内左键放点/选点、滚轮调整高度；世界内方向键挪动控制点。
你可以在游戏按键设置中将 `编辑修饰符` 从 `左 Ctrl` 改绑为 `Alt` 等其他键位。

### Q4：多人服务器上普通玩家按 `H` 打不开地图？
检查服务端是否通过 `/roadweaver mapaccess mode ops_only` 限制了地图权限。OP 可执行 `/roadweaver mapaccess info` 查看当前模式，并用 `/roadweaver mapaccess allow <玩家>` 授权或切回 `/roadweaver mapaccess mode all`。

### Q5：如何更换 H 地图的背景底图？
无需手动切换开关：客户端会自动按优先级使用已安装的兼容模组底图——**Diorama `0.11.x+1.21/1.21.1` 俯视快照** → **Xaero's World Map 会话底图** → 道路自身采样底图。

---

## 规划、施工与性能

### Q6：创建新世界时为什么一直卡在加载界面或等待很长时间？
1. **合装串行等待**：若同时安装了河流（Streams Reflowing）或长城（PlainCraft Great Wall），道路必须等待河流和长城先就绪才会启动自身规划，这是保证跨模组不互相覆盖的**严格串行设计**。
2. **初始半径过大或地形模组较重**：`planning.initialPlanRadiusChunks` 默认 `128` 区块。若安装了 Tectonic 等复杂地形模组，规划耗时与面积成正比，可将初始半径下调至 `64` 并确保 `performance.spawnFirst = true`。
3. **长高差山地阻塞（已知问题 `A104`）**：极端高差与复杂约束下的远端连接可能花费较长时间求解；首村连通后 `spawnFirst` 会先放行进入世界，余路转后台续建。

### Q7：为什么有些道路经过村庄或遗迹时突然断了一小段？
这通常是 **结构保护缺口（`PROTECTED_GAP`）** 的正常表现：RoadWeaver 优先保护原有建筑与功能方块（如村庄房屋、容器、传送石、长城墙体等），在绕行受阻时宁可跳过受保护列保留缺口，也不会拆毁建筑。

### Q8：为什么开启了 `roadAppearance.tunnelEnabled` 或 `landTunnelEnabled` 后仍然有隧道/不建隧道？
这两个开关**控制不同场景**，请勿混淆：
- `roadAppearance.landTunnelEnabled`（默认 `true`）：控制**陆地高地**是否允许规划隧道（明挖超过 `10` 格时优先选洞）。
- `roadAppearance.tunnelEnabled`（默认 `false`）：仅控制**水域跨越（含跨海）**是否允许转为水下/海底隧道！

### Q9：OpenCL GPU 粗采样需要额外下载什么吗？会加速地图绘制吗？
不需要额外安装 Java 库（LWJGL OpenCL Java 接口与多平台 natives 已随主包提供），只要显卡驱动提供 OpenCL ICD 即可自动识别。但请注意：
- OpenCL **仅用于粗地形高度采样**，且默认游玩期（`runtimeCoarseUseCpuInGameplay = true`）会切回 CPU 避免抢占渲染帧率；
- **精确地形采样**固定使用 CPU（保证与原版 `NoiseChunk` 逐格一致）。

### Q10：修改配置后，已经生成出来的旧路会立刻重铺吗？
不会。配置界面顶部的提示已明确说明：**生成参数只影响新规划与新施工，既有已完成的道路不会自动拆毁重建**。但修改参与规划指纹的参数会使缓存/预热就绪标识失效，促使新波次或未完成路线按新配置求解。
