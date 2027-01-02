# ![云游四海 · 道路重制版 · ROADWEAVER REMASTERED](docs/plaincraft-cover.png)

**[云游四海](https://github.com/My-World-Traveling-the-World)**　·　Minecraft 1.21.1　·　Fabric　·　Java 21　·　`2.3.1-1.21.1-plaincraft-direct-core.0.9.328`

按 **H** 查找村庄，切换底图查看桥隧和路口。按 **J** 进入路线编辑器，在三维地形上手绘道路。自动规划会复核村口接点、水面和受保护建筑的边界。

[文档中心](docs/README.md)　·　[快速开始](docs/guide/quick-start.md)　·　[配置指南](docs/guide/configuration.md)　·　[模组联动](docs/integration/overview.md)　·　[更新记录](CHANGELOG.md)　·　[参与贡献](CONTRIBUTING.md)　·　[安全策略](SECURITY.md)

**Chunky 沿线预检**　`0.9.328` 按开局硬件预算分配道路规划通道，受共享池上限和堆压力调节。长城、黄金树和圣名之城共用这条流程。先等待河网实际完成，再检查道路区域、复核两侧村庄。单批超过 60 秒也能继续，取消后停止追加批次。搭配 Chunky AutoGen `0.7.61` 和河流 `fix31`，按 `P` 查看阶段进度。

**村口接驳**　沿线复核会合并相邻窗口，逐村查找同侧路网。优先尝试新连接，只有旧路可选时重新求解，完整新路通过验收后才替换旧路。村口在 16 格内接回同村已确认的小路，涉水处先检查桥涵，改线后再复查长城和两座巨构的保护范围。[施工与结构扫描记录](HANDOFF.md)

**沿线道路保护**　粗选先按路幅绕开长城群系。固定端点落在保护范围内或无法绕行时，仍保留可铺路段。遇到多座建筑，单栋绕行失败后用剩余次数处理下一栋。普通路贴楼时可以在另一侧保留含中心线的连续三格铺面，重新核验施工体积。桥涵间单站深填可接短跨，施工实测临沟时可接涵洞端面或托住局部路肩。已批准整格陡坡会按实际铺面重验缺口。

## 核心特性与实现状态

| 特性模块 | 状态 | 能力说明 |
| --- | --- | --- |
| **测地路网规划（PIPELINE + BAND）** | ✅ 已实现 | 基于测地代价最小生成树（MST）连边与分量补连，结合 Finsler 度量、Fast Marching 与弹性带平滑生成主世界道路（`minecraft:overworld`）。 |
| **纵断面求坡与半砖缓坡** | ✅ 已实现 | 依据水平里程与两段高差约束（`GradeCap`）求解可施工高程，支持整砖与半砖平滑衔接、局部山体绕行与之字弯。 |
| **建筑避让与村口接驳** | ✅ 已实现 | 在实际碰撞处尝试绕行。普通路只有外缘碰到建筑时可局部收窄路肩，村口可接回同村原有土径。涉水处先核对桥涵。改线后复查建筑、长城和巨构保护范围。新规划和重新规划时生效。[验证记录](HANDOFF.md) |
| **桥梁、短跨与涵洞** | ✅ 已实现 | 默认优先走陆地，必要时过水。支持程序化桥梁、模板桥（含桥墩、海晶灯和弧线弯曲）、深水浮标、干洼地和窄河短跨、浅水涵洞。短引道相连的模板桥统一木色，分别保留桥台。 |
| **跨路并行共桥协商** | 🧪 实验性 | `bridge.shareRadius`（默认 `24` 格）在粗规划阶段协商共享过河点；施工前仍会核对实际桥面之后再复用。 |
| **陆地与水下/海底隧道** | ✅ 已实现 | 支持陆地高地隧道、干封防水衬砌、山腰半开放断面与跨海海底隧道转换，以及路面突起削平控制。 |
| **路旁设施与路边聚落** | ✅ 已实现 | 随路生成路灯、路标、路旁小型结构与路旁村庄，并提供 2 项路面踏足进度（`初识道路` / `踏上铺装道路`）。 |
| **H 路网地图与双底图兼容** | ✅ 已实现 | 按 **H** 打开全屏道路地图，支持结构搜索、筛选、传送、权限控制（`/roadweaver mapaccess`）、玩家笔记，以及 **Diorama** 原生斜视地形底图与 **Xaero 世界地图** 兼容底图。桥梁描边、隧道虚线和半格铺面随相机投影，详细地形数据可用时按深度遮挡。 |
| **J 键 3D 手绘路线编辑器** | ✅ 已实现 | 支持地图内画线与世界内 **J** 键实时 3D 拖拽编辑，共提供 **17 个可自定义键位**（含分段切换为路/桥/隧道、施工预览与区块预加载）。 |
| **OpenCL GPU 粗采样与 CPU 回退** | ✅ 已实现 | 粗地形高度批量采样支持 OpenCL GPU 加速并自动回退至 CPU；精确地形采样固定运行于 CPU，游玩期默认回落 CPU 避免抢占渲染。 |
| **长高差山地远端接坡 / 多层桥隧核查** | 🚧 开发中 | 离线回放与局部修坡已持续推进，长距离大高差整网落盘（`A104`）、路幅与多层桥隧断面（`A109`）、缺样恢复（`A110`）及预热耗时优化（`A112`）仍在迭代中。 |
| **长城群系避让** | ✅ 已实现 | 粗选和路幅复核共用长城群系边界。绕行无解时按实际命中范围停铺，保留范围外道路。合装启动仍严格串行。 |
| **ModMenu 配置入口** | 🧩 可选 | 安装 ModMenu 后，在模组列表中选中 RoadWeaver，点击配置按钮。创建世界界面和 H 地图也能打开同一配置页。 |

---

## 安装与依赖

> 完整版本要求、客户端/服务端部署细节见 [安装指南](docs/guide/installation.md) 与 [依赖矩阵](docs/integration/dependencies.md)。

| 类型 | 模组 / 组件 | 版本要求 | 说明 |
| --- | --- | --- | --- |
| **运行环境** | Minecraft / Fabric Loader / Java | `1.21.1` / `>=0.16.10` / `Java 21` | 服务端与客户端均需安装 |
| **必需前置** | Fabric API | 最新 `1.21.1` 兼容版 | 基础事件、网络与命令接口 |
| **必需前置** | [PlainCraft Worldgen API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API/releases)（`roadweaver_api`） | `>=1.4.0` | 独立公共契约模组（主包已校验不内嵌该 API） |
| **可选联动** | Streams Reflowing / PlainCraft Great Wall / Tan's Huge Trees | 兼容版本 | 河流、长城与巨树占地保护及顺序启动 |
| **可选底图** | Diorama（`0.11.x+1.21/1.21.1`） / Xaero's World Map（`xaeroworldmap`） | 对应兼容版本 | 为 H 道路地图提供原生斜视地形或俯视底图（未安装也可正常使用） |

---

## 严格串行世界生成与模组联动

合装云游四海系列模组时，主世界初始生成严格遵循 **串行启动闸门（`RoadStartupGate`）**，按阶段依次释放控制权，不跳过未就绪的前置阶段（未安装对应模组时自动视该阶段通过）：

```mermaid
flowchart LR
    A["1. 河流生成 (Streams Reflowing)"] -->|"RiverPlanApi.startup() 就绪"| B["2. 长城预热 (PlainCraft Great Wall)"]
    B -->|"GreatWallReadinessApi 就绪"| C["3. 道路规划 (RoadWeaver Remastered)"]
    C -->|"InitialGenManager.begin()"| D["整网并发规划与局部修复"]
    D -->|"保存路网并提交施工队列"| E["进入世界，随区块加载铺路"]
```

### 联动精度边界（如实说明）

- **Streams Reflowing（河流）**：通过独立契约 `RiverPlanApi`（`StreamsPlanContractAccess`）读取河道、走廊与湖泊规划水位，用于选线与过水断面；`RoadWeaverPathFeature` 保留兼容包名以避免道路顶层施工被河流通用植被否决误拦。
- **PlainCraft Great Wall（万里长城）**：
  - ✅ **已接入**：在 **施工与最终结构验证** 阶段，通过 `GreatWallRoadGuard` → `WallRoadAdapter`（`WallRoadApi`）拦截撞墙写块、挖方、清理、桥梁、浮标、装饰与地形压印，使道路在墙脚停止。
  - 长城群系范围内停止铺路，范围外道路继续生成。门洞协商已取消，联合实机核对归入 `L02`。
- **Tan's Huge Trees**：通过 `ApiBackendImpl` / `HugeTreeReservation` 在树干投影写方块前预留精确占用列，道路规划避让并于区块道路施工完成后释放。
- **Diorama 与 Xaero 世界地图**：优先检测受支持的 Diorama `0.11.x+1.21/1.21.1` 原生斜视视口（`DioramaBackgroundCompat`），若未安装或不可用可由 `XaeroMapBackgroundRenderer` 复用 Xaero 世界地图会话作为底图；两者均为只读借用，不修改原地图存档与标记。
- **Chunky AutoGen / HyperSpeed**：通过 `RoadLoadSignalsRegistry`（`LoadSignalBridge`）接入多源负载信号，在玩家高速移动或区块预生成独占期间自动降载让路。

---

## 常用操作与快捷键

- **打开道路地图**：按 **`H`**（可在游戏设置中修改）；地图底部 Dock 提供搜索、筛选、刷新、手动连线、删线、手绘编辑、端点标记开关与配置入口。
- **切换 3D 路线编辑器**：在世界内按 **`J`** 进入/退出手绘路线编辑模式；按住编辑修饰符（默认 **`左 Ctrl`**）配合方向键与鼠标滚轮调整控制点位置与高度，共支持 **17 个可绑定按键**。
- **配置入口**：通过 **创建世界界面 → 游戏标签页 → RoadWeaver 配置**，或打开 **H 道路地图 → 点击设置图标**；配置文件位于 `config/roadweaver/roadweaver.json`。
- **多人服务器地图权限**（需 OP 权限等级 2）：
  - `/roadweaver mapaccess info` — 查看当前地图权限模式与白名单
  - `/roadweaver mapaccess mode all | ops_only` — 切换所有玩家可用或仅 OP/白名单可用
  - `/roadweaver mapaccess allow <player>` / `deny <player>` — 授权或移除指定玩家

完整按键表与命令说明见 [命令与快捷键](docs/guide/commands.md)。

---

## 文档导航

- 📚 **[文档总览](docs/README.md)** — 完整目录索引
- 🚀 **[玩家指南](docs/guide/quick-start.md)** — [安装](docs/guide/installation.md) · [玩法机制](docs/guide/gameplay.md) · [全量配置手册](docs/guide/configuration.md) · [命令与键位](docs/guide/commands.md) · [常见问题](docs/guide/faq.md)
- 🔗 **[联动与集成](docs/integration/overview.md)** — [依赖关系](docs/integration/dependencies.md) · [兼容性说明](docs/integration/compatibility.md) · [世界生成协同](docs/integration/world-generation.md)
- 🧩 **[公共 API](docs/api/README.md)** — 独立前置 `roadweaver_api` 与包分离约束
- 🏗️ **[架构设计](docs/architecture/overview.md)** — [生命周期](docs/architecture/lifecycle.md) · [数据流](docs/architecture/data-flow.md) · [寻路与纵坡算法](docs/architecture/algorithms.md) · [持久化存储](docs/architecture/persistence.md) · [性能与 OpenCL](docs/architecture/performance.md)
- 🛠️ **[开发与构建](docs/development/building.md)** — [测试与回归](docs/development/testing.md) · [代码结构](docs/development/code-structure.md) · [故障排查](docs/development/troubleshooting.md)
- 📌 **[维护与状态](docs/maintenance/known-issues.md)** — [已知问题](docs/maintenance/known-issues.md) · [路线图](docs/maintenance/roadmap.md) · [开发交接](HANDOFF.md) · [任务清单](TASKS.md)

---

## 致谢与许可

- 原作基于 [shiroha233 的 RoadWeaver](https://github.com/shiroha-233/RoadWeaver) 进行深度架构重制与算法迭代。
- 设计灵感亦借鉴自 [Countered's Settlement Roads](https://modrinth.com/mod/countereds-settlement-roads) 与 [RoadArchitect](https://github.com/FranckRJ/RoadArchitect)。
- 本项目采用 [MIT 许可证](LICENSE) 开源；第三方声明与版权归属请参阅 [NOTICE](NOTICE)。

---

[公开项目目录](https://github.com/My-World-Traveling-the-World/.github/blob/main/README.md)　·　[河流](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)　·　[长城](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)　·　[世界生成 API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)　·　[契约检查](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered/actions/workflows/contract-check.yml)
