# 命令与快捷键

本文档列出 RoadWeaver Remastered 当前代码已注册的 **全部服务器命令** 与 **全部 17 个客户端按键绑定**（`ClientInit` + `RouteKeys`）。

---

## 1. 服务器命令

主命令为 `/roadweaver`，用于管理多人服务器或局域网联机中的道路地图访问权限（默认要求 **OP 权限等级 2**）。

### `/roadweaver mapaccess`

| 子命令 | 权限要求 | 作用说明 |
| --- | --- | --- |
| `/roadweaver mapaccess info` | OP 等级 2 | 查询当前地图开启模式（`all` 或 `ops_only`）以及额外白名单玩家列表。 |
| `/roadweaver mapaccess mode all` | OP 等级 2 | 允许服务器内**所有玩家**打开 H 道路地图。 |
| `/roadweaver mapaccess mode ops_only` | OP 等级 2 | 仅允许 **OP（权限等级 >= 2）与额外授权白名单玩家**打开 H 道路地图。 |
| `/roadweaver mapaccess allow <player>` | OP 等级 2 | 将指定玩家加入额外授权白名单，立即同步到在线客户端。 |
| `/roadweaver mapaccess deny <player>` | OP 等级 2 | 将指定玩家从额外授权白名单移除，立即同步到在线客户端。 |

> **说明**：当服务器切换为 `ops_only` 时，没有权限的玩家按 `H` 键将无法打开道路地图界面，并且服务端不会下发/接受地图管理操作。

---

## 2. 客户端快捷键（全部 17 个可自定义键位）

所有按键均注册为 Minecraft 原生 `KeyMapping`，可在游戏内 **选项 → 按键绑定（控制）** 中自由修改。

### 2.1 基础功能（分类：`RoadWeaver`）

| 内部键名 | 默认按键 | 功能说明 |
| --- | --- | --- |
| `key.roadweaver.open_map` | **`H`** | 打开 / 关闭全屏 **道路地图**。 |
| `key.roadweaver.toggle_route_edit` | **`J`** | 在 3D 世界内切换开启 / 退出 **手绘路线编辑模式**。 |

---

### 2.2 手绘路线编辑器（分类：`阡陌交通·手绘路线`）

> ⚠️ **编辑修饰符规则**：无论在 **3D 世界内** 还是 **H 道路地图界面**，方向挪位、地图点选/放点与滚轮调高度均需要 **按住编辑修饰符（默认 `左 Ctrl`）** 才触发编辑器操作；不按住修饰符时，鼠标拖拽、滚轮缩放、世界行走与快捷栏操作完全保持原版行为。

| # | 内部键名 | 默认按键 | 作用范围 | 功能说明 |
| --- | --- | --- | --- | --- |
| 1 | `key.roadweaver.route.edit_modifier` | **`左 Ctrl`** | 地图 / 世界 | **编辑修饰符**：按住才允许编辑点位，避免与拖动地图或正常操作冲突。 |
| 2 | `key.roadweaver.route.speed_boost` | **`左 Shift`** | 地图 / 世界 | **加速键**：按住时挪位与调高步长 **×8**（独立于原版潜行键）。 |
| 3 | `key.roadweaver.route.move_forward` | **`↑`（上方向键）** | 3D 世界 | 沿玩家朝向前进挪动所选路线点。 |
| 4 | `key.roadweaver.route.move_back` | **`↓`（下方向键）** | 3D 世界 | 沿玩家朝向后退挪动所选路线点。 |
| 5 | `key.roadweaver.route.move_left` | **`←`（左方向键）** | 3D 世界 | 向左挪动所选路线点。 |
| 6 | `key.roadweaver.route.move_right` | **`→`（右方向键）** | 3D 世界 | 向右挪动所选路线点。 |
| 7 | `key.roadweaver.route.cycle_kind` | **`G`** | 地图 / 世界 | 循环切换当前选定分段类型：**`路 → 桥 → 隧道`**。 |
| 8 | `key.roadweaver.route.delete_point` | **`Delete`** | 地图 / 世界 | 删除当前选中的控制点。 |
| 9 | `key.roadweaver.route.insert_point` | **`Insert`** | 地图 / 世界 | 在当前选中点与下一点之间插入一个中间控制点。 |
| 10 | `key.roadweaver.route.undo` | **`Z`** | 地图 / 世界 | 撤销上一步路线编辑操作。 |
| 11 | `key.roadweaver.route.open_height` | **`Y`** | 地图界面 | 打开高度输入弹窗，为选中点精确输入目标 `Y` 坐标（回车确认）。 |
| 12 | `key.roadweaver.route.confirm_build` | **`B`** | 地图 / 世界 | 弹出确认并提交手绘路线施工（需在编辑器内按住或点击确认）。 |
| 13 | `key.roadweaver.route.toggle_preview` | **`P`** | 3D 世界 | 开关 3D 世界内的施工范围/轮廓预览（无需按住 `Ctrl`）。 |
| 14 | `key.roadweaver.route.toggle_hud` | **`K`** | 3D 世界 | 展开 / 收起屏幕左侧竖排手绘路线操作面板（HUD）。 |
| 15 | `key.roadweaver.route.abort_preload` | **`U`**（需配合修饰符） | 3D 世界 | **必须同时按住 `编辑修饰符`（默认 `左 Ctrl + U`）**：中止继续预加载新区块，已铺路段保留，未处理部分交回后台回填。 |

---

## 3. H 地图内常用辅助快捷键

在打开 `RoadMapScreen`（道路地图）时，还支持以下固定界面操作键（`MapInputHandler` / `RoadMapScreen`）：

- **`W / A / S / D`** 或 **方向键**：平移地图视野
- **`=` / `+`（小键盘加号）**：放大地图
- **`-`（减号 / 小键盘减号）**：缩小地图
- **`Home`**：将地图视角归中到玩家当前位置
- **`End`**：将地图视角归中到世界出生点
- **`Esc`**：关闭当前打开的侧栏面板、输入框或退出地图界面
