# 已知问题与限制

本文档如实记录当前基线（`2.3.1-1.21.1-plaincraft-direct-core.0.9.321`）中已确认的待解决缺陷、跨模组未完成项与代码/配置层已知限制。

---

## 1. 功能与算法在研项（摘自 [TASKS.md](../../TASKS.md)）

| 编号 | 优先级 | 问题与现状说明 |
| --- | --- | --- |
| **`A104`** | **P1** | **长高差山地远端纵坡搜索**：前向临时平台映射与反向接点高山恢复的离线验证已推进，但完整主世界真实种子长距离整网自动规划与 `network_saved` 落盘仍待隔离服实机复测通过。 |
| **`A109`** | **P1** | **路宽与多层桥隧断面联动**：需进一步核查 3–9 格宽、深切 9–11 格、岸边、岩浆与禁洞场景下的预计跨度、洞壳覆盖与施工缺口；并核定 `tunnelEnabled` 对陆地/海底/装饰的精确作用域。 |
| **`A110`** | **P1** | **采样缺列恢复与提前拒绝**：区分未知/阻挡/空地，完善缺列合并补采与过期失效，逐项核查内部坡窗提前退出、结构绕路裁剪与单肩受阻拒建。 |
| **`A112` / `A91`** | **P1** | **整轮预热、终验与施工耗时尖峰**：虽然已加入后台施工计划预热（`RoadConstructionPrewarm`）与局部查询复用，但完整服务端 Tick 仍有少量 `>50ms` 尖峰与冷启动首次回填开销待继续拆解优化。 |
| **`L01`** | **P1** | **跨模组串行启动全场景核验**：`RoadStartupGate` 代码已接线，仍需在隔离服系统验证前置缓慢、终态失败、取消、部分发布、重开与迟到通知场景。 |
| **`L02`** | **P1** | **长城过墙保护与城门穿行协商**：目前**仅在施工与最终验证阶段**通过 `GreatWallRoadGuard` 查询 `WallRoadApi` 并止于墙脚；**粗路径规划阶段尚未读取墙体占地，城门穿行/开口协商尚未接线**。 |

---

## 2. 界面、配置与工程结构已知限制

1. **ModMenu 配置入口缺失**
   - `fabric/src/main/resources/fabric.mod.json` 未声明 `entrypoints.modmenu`，导致在 ModMenu 模组列表中看不到配置按钮。当前替代入口为 **创建世界界面 → 游戏标签页 → RoadWeaver 配置** 与 **H 道路地图底部 Dock → 打开配置**。
2. **`tunnelEnabled` 与 `landTunnelEnabled` 命名易混淆**
   - `roadAppearance.tunnelEnabled`（默认 `false`）仅控制**水域跨越（含跨海）**是否转为水下/海底隧道；**陆地高地隧道**由 `roadAppearance.landTunnelEnabled`（默认 `true`）独立控制。
3. **`fabric.mod.json` 联系地址仍为上游仓库**
   - `fabric.mod.json` 中的 `contact.homepage` 与 `contact.sources` 仍填写为 `https://github.com/shiroha-233/RoadWeaver`，尚未更新为当前仓库地址。
4. **Mixin 兼容级别配置滞后**
   - `fabric/src/main/resources/roadweaver.mixins.json` 中的 `"compatibilityLevel"` 仍声明为 `"JAVA_17"`，而项目编译与运行环境要求为 `Java 21`。
5. **1.21 资源目录存在复数历史目录残留**
   - `common/src/main/resources/data/roadweaver/` 中同时存在新版单数目录（`advancement/`、`loot_table/`、`structure/`、`tags/item/`）与旧复数目录（`advancements/`、`loot_tables/`、`structures/`、`tags/items/`）；Minecraft 1.21.1 实际加载单数目录。
6. **精确地形采样不支持 GPU 加速**
   - 为保证方块级高度与原版噪声一致，精确地形采样固定运行于 CPU；OpenCL 仅加速粗采样，且游玩期默认回落至 CPU。
7. **仅支持主世界生成**
   - 下界与末地不生成道路，也不触发初始路网规划与 `RoadStartupGate` 前置等待。
