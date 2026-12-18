# 📚 RoadWeaver Remastered 文档中心

欢迎查阅 **云游四海 · 道路重制版（RoadWeaver Remastered）** 的官方文档。本文档全部基于仓库当前代码（`2.3.1-1.21.1-plaincraft-direct-core.0.9.321`）核对整理，涵盖安装、玩家上手、全量配置、跨模组联动、系统架构与开发测试。

---

## 玩家与服主指南

| 文档 | 内容摘要 |
| --- | --- |
| [安装与依赖](guide/installation.md) | 必需前置、可选内嵌/联动模组、单人与多人服务端部署要求、ModMenu 入口现状 |
| [快速开始](guide/quick-start.md) | 首次建图流程、等待画面进度条、H 地图与 J 键 3D 路线编辑器入门 |
| [核心玩法与机制](guide/gameplay.md) | 自动路网、程序桥/模板桥/浮标、涵洞与短跨、陆地/水下/海底隧道、路旁聚落、进度、H 地图与 J 键编辑 |
| [全量配置指南](guide/configuration.md) | 配置文件路径、UI 入口、10 个子配置对象共 198 项参数的默认值/范围/热更新与缓存失效规则 |
| [命令与快捷键](guide/commands.md) | `/roadweaver mapaccess` 权限管理命令与全部 17 个可自定义键位 |
| [常见问题（FAQ）](guide/faq.md) | 开局等待、配置找不到、ModMenu 入口、OpenCL 回退、桥隧行为、长城联动边界等高频问题 |

---

## 联动、集成与公共 API

| 文档 | 内容摘要 |
| --- | --- |
| [联动总览](integration/overview.md) | 云游四海生态集成矩阵（河流、长城、巨树、地图底图、负载协调、地形模组） |
| [依赖与版本契约](integration/dependencies.md) | 必需依赖、可选联动版本约束、编译期与运行期契约拆分方式 |
| [模组兼容性说明](integration/compatibility.md) | Streams Reflowing、PlainCraft Great Wall、Tan's Huge Trees、Diorama、Xaero、Chunky、HyperSpeed、OTYG、RTF |
| [世界生成与串行协调](integration/world-generation.md) | `RoadStartupGate` 严格串行启动、河流/长城预热门、施工避让与植被拦截实现 |
| [公共 API 说明](api/README.md) | 外置 `PlainCraft-Worldgen-API`（`roadweaver_api`）、`ApiBackendImpl`、`separate-road-api.gradle` 守卫与 `RoadWeaverPathFeature` |

---

## 系统架构与原理

| 文档 | 内容摘要 |
| --- | --- |
| [架构总览](architecture/overview.md) | 模块拆分（`common` / `fabric`）、分层职责与包依赖守卫 |
| [生命周期管理](architecture/lifecycle.md) | 服务端启动、串行等待、开局/断点续建、后台空闲生成、停服清理与客户端重置 |
| [数据流设计](architecture/data-flow.md) | 从结构预测、地形采样、MST 连边、BAND 求解、纵断面求坡到分块施工与地图发布的数据流转 |
| [寻路、纵坡与桥隧算法](architecture/algorithms.md) | PIPELINE MST、Finsler 度量 + FMM + 弹性带、8→4→2→1 加密、GradeCap 窗口、桥涵/隧道/半开放断面分类 |
| [持久化存储设计](architecture/persistence.md) | 分片道路存储、v3 施工台账、结构/连接分页、粗地形瓦片缓存、断点续传与客户端笔记 |
| [性能优化与 OpenCL](architecture/performance.md) | OpenCL GPU 粗采样与 CPU 回退、游玩期防卡顿让路、4ms 跨刻施工预算、预热与线程调度 |

---

## 开发、测试与维护

| 文档 | 内容摘要 |
| --- | --- |
| [构建指南](development/building.md) | JDK 21、Gradle 8.8、同级契约 JAR（API/长城/河流/Diorama）配置与打包产物 |
| [测试与回归指南](development/testing.md) | `:common:roadJUnitRegressionSuite`、`:fabric:test`、GameTest、`verify.ps1`、契约与证据 Python 工具 |
| [代码结构导航](development/code-structure.md) | `common`、`fabric`、`scripts` 目录结构与核心类索引 |
| [开发与构建排错](development/troubleshooting.md) | 缺同级契约 JAR、OpenCL 驱动、Gradle 守护进程、架构守卫与源码行数限制处理 |
| [已知问题与限制](maintenance/known-issues.md) | 已确认待解决缺陷（`A104`/`A109`/`A110`/`A112`/`L01`/`L02`）与结构性技术债清单 |
| [开发路线图](maintenance/roadmap.md) | 当前迭代重点、跨模组联动里程碑与长期目标 |

---

## 仓库核心追踪文档

- [更新记录（CHANGELOG）](../CHANGELOG.md)
- [当前开发交接（HANDOFF）](../HANDOFF.md)
- [任务追踪清单（TASKS）](../TASKS.md)
- [历史对照与清单归档](J9-逐文件整理清单.md)
