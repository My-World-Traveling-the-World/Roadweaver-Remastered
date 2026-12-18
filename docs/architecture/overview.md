# 架构总览

RoadWeaver Remastered 采用 Architectury 多模块分层设计：核心算法、配置模型、持久化与地图 UI 全部沉淀在 **`common`** 模块中，而 Fabric 生命周期钩子、网络注册、Mixin 与平台存储实现位于 **`fabric`** 模块。

---

## 1. 模块边界

| 模块 | 职责边界 |
| --- | --- |
| **`common`** | 纯 Java 与 Mojang 官方映射下的核心领域模型、配置元数据、MST 拓扑、Finsler/FMM/弹性带寻路、纵断面求坡、桥隧分类、分片存储、手绘路线编辑器、H 地图逻辑与 OpenCL 采样器。通过 `@ExpectPlatform` 向平台侧暴露最小桥接端口。 |
| **`fabric`** | Fabric `ModInitializer` / `ClientModInitializer`、世界数据附件（`WorldDataAttachment`）、网络通道绑定（`MapNetworkFabric` / `MapClientNetworkFabric`）、Cloth Config 屏幕适配（`ConfigScreenFactoryImpl`）、Diorama 底图兼容、GameTest 与服务端 Mixin。 |

---

## 2. 核心分层与包关系

```mermaid
flowchart TD
    UI["客户端界面与交互 (client.map / client.route / client.fabric)"] --> Net["网络与权限 (network / command / map.permission)"]
    Net --> Gen["生命周期与调度 (generation / runtime)"]
    Gen --> Plan["区域规划与拓扑 (planning / topology / search)"]
    Plan --> Solver["求解桥接与算法核心 (solverbridge / metric / band / pipeline)"]
    Solver --> Logic["纵坡、桥隧、保护与施工几何 (pathlogic / postprocess)"]
    Logic --> Worldgen["世界生成与区块补建 (worldgen.road / decoration / structures)"]
    Gen --> Persist["持久化与台账 (persistence / persistence.sharded / persistence.chunk)"]
    Compat["跨模组兼容与 API 后端 (compat / apiimpl)"] --> Gen
    Compat --> Logic
    Config["元数据配置与预设 (config / config.meta / config.sub)"] --> Gen
    Config --> Solver
    Config --> Logic
```

---

## 3. 架构守卫（Ratchet 机制）

仓库在 `:common:roadJUnitRegressionSuite` 中运行以下架构测试，确保结构不随迭代退化：

- **`ArchitectureGuardTest` & `JavaDependencyScanTest`**：锁死包间引用方向与允许的跨包引用次数基线（采用“只许降不许升”的棘轮机制）。
- **`ConfigKeyTableConsistencyTest` & `ConfigMenuBindingTest`**：校验 `ModConfig` 字段、`*Keys.java` 元数据与 UI 控件的 100% 双向一致。
- **`ApiModulePurityTest`**：验证公共 API 边界与包纯净性。
- **`ChineseCommentGuardTest` & `ChineseLogGuardTest`**：强制生产代码具备规范的中文文件头职责注释与日志。
- **`scripts/audit/check_source_sizes.py`**：强制受维护源码文件有效代码不超过 `1000` 行。
