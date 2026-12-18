# 安装指南

本指南介绍 **RoadWeaver Remastered（`2.3.1-1.21.1-plaincraft-direct-core.0.9.321`）** 在单人游戏与多人专用服务端上的安装要求。

---

## 1. 基础环境要求

| 组件 | 要求 | 说明 |
| --- | --- | --- |
| **Minecraft** | `1.21.1` | 与 `fabric.mod.json` 声明一致 |
| **模组加载器** | Fabric Loader `>= 0.16.10` | 构建基线为 `0.16.14` |
| **Java 运行时** | **Java 21+** | `fabric.mod.json` 要求 `"java": ">=21"` |

---

## 2. 必需依赖模组

请将以下模组一同放入 `mods/` 目录：

1. **RoadWeaver Remastered** 主包（`roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar`）
2. **Fabric API**（对应 Minecraft `1.21.1`）
3. **PlainCraft Worldgen API（`roadweaver_api`）**：版本要求 **`>= 1.3.0`**，下载地址：[PlainCraft-Worldgen-API Releases](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API/releases)
   > **说明**：道路主包已通过构建守卫（`separate-road-api.gradle`）确保不内嵌 `roadweaver_api`，因此**必须独立安装一份**，与河流/长城等关联模组共用同一份前置。
4. **Cloth Config API（`cloth-config2`）**：虽然 `fabric.mod.json` 声明了对 `cloth-config2` 的依赖，且正式构建的 `fabric/build.gradle` 已通过 `include` 将 `cloth-config-fabric:15.0.130` 与 `architectury-fabric:13.0.6` 内嵌于主包中，建议整合包仍保留标准版本兼容检查。

---

## 3. 可选联动与增强模组

| 模组 | 模组 ID / 说明 | 作用 |
| --- | --- | --- |
| **Streams Reflowing** | `streamsreflowing` | 提供规划河道、走廊与湖泊水面数据，并与道路保持严格串行开局顺序 |
| **PlainCraft Great Wall** | `plaincraft_great_wall` | 在河流之后、道路之前预热长城；道路施工与最终结构验证时止于墙脚 |
| **Tan's Huge Trees** | `tanshugetrees` 兼容版 | 通过 `roadweaver_api` 预留巨树树干占位列，道路避让 |
| **Diorama** | `diorama`（`0.11.x+1.21/1.21.1`） | 为 H 道路地图提供实时只读地表俯视快照底图 |
| **Xaero's World Map** | `xaeroworldmap` | 未启用 Diorama 底图时，自动复用 Xaero 地图会话绘制道路地图背景 |
| **Chunky AutoGen / HyperSpeed** | `chunky-autogen` / `hyperspeed`（通过 `roadweaver_api` 注册负载信号） | 在区块预生成或高速移动时协调道路后台线程让路 |
| **OpenCL 显卡驱动（ICD）** | 系统自带显卡驱动 | 若显卡支持 OpenCL，可加速粗地形批量采样（主包已随附 LWJGL OpenCL Java 接口与 natives，无 ICD 时自动回退 CPU） |

> 即使完全不安装上述任何可选模组，RoadWeaver Remastered 仍可独立运行全部规划、施工、H 地图与 J 键 3D 编辑功能。

---

## 4. 客户端与服务端部署区别

- **单人游戏**：在客户端 `mods/` 安装全部必需模组及需要的可选模组即可。
- **多人专用服务端**：
  - **服务端**必须安装：RoadWeaver Remastered、Fabric API、`roadweaver_api >= 1.3.0`（以及服务端使用的世界生成联动模组）。
  - **客户端**必须安装：RoadWeaver Remastered、Fabric API、`roadweaver_api >= 1.3.0`（否则无法使用 H 道路地图、J 键 3D 编辑器与网络同步包）。
  - 纯客户端模组（如 Diorama、Xaero's World Map）只需安装在客户端，无需放入专用服务端。

---

## 5. 已知安装与入口提示

- ⚠️ **ModMenu 入口缺失**：当前 `fabric.mod.json` 未注册 `modmenu` entrypoint，因此 ModMenu 模组列表中的“配置”按钮不会出现。请在 **创建世界界面 → 游戏标签页 → RoadWeaver 配置** 或 **进入世界后按 `H` → 点击地图底部 Dock 的“打开配置”** 中修改设置。
- ⚠️ **仅生成于主世界**：RoadWeaver Remastered 目前仅在主世界（`minecraft:overworld`）规划和铺设道路，下界与末地不受影响。
