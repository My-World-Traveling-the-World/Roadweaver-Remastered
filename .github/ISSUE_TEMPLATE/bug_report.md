---
name: 缺陷报告 (Bug Report)
about: 报告崩溃、道路规划/施工异常、卡顿、地图或联机问题
title: "[Bug] "
labels: bug
assignees: ""
---

## 问题描述
请清晰、简要地描述发生了什么问题，以及它与预期行为的差异。

---

## 运行环境（请如实填写）
- **Minecraft 版本**：`1.21.1`
- **Fabric Loader 版本**：
- **RoadWeaver Remastered 版本**：（例如 `2.3.1-1.21.1-plaincraft-direct-core.0.9.321`）
- **PlainCraft Worldgen API (`roadweaver_api`) 版本**：
- **运行模式**：[ ] 单人游戏 / [ ] 专用服务端 + 客户端
- **联动模组（如有安装请勾选或填写版本）**：
  - [ ] Streams Reflowing（版本：）
  - [ ] PlainCraft Great Wall（版本：）
  - [ ] Tan's Huge Trees（版本：）
  - [ ] Diorama / Xaero's World Map（版本：）
  - [ ] Chunky AutoGen / HyperSpeed / C2ME / Tectonic / 其他地形模组（版本：）

---

## 复现步骤
1. 世界种子 / 地形预设（如适用）：
2. 关键配置改动（若改动了 `config/roadweaver/roadweaver.json`，请说明或附上）：
3. 问题坐标（`X, Y, Z`）与操作步骤：
4. 实际结果：

---

## 日志与证据（提交前请脱敏）
> ⚠️ 请在上传日志前移除本机用户名与绝对路径（如个人主目录、启动器或实例绝对路径等）。

- 请附上 `logs/latest.log` 中的报错段落或关键 `[INITIAL-WARMUP]` / `RoadWeaver` 日志。
- 如涉及施工缺口、桥隧异常或 OpenCL 报错，请一并说明显卡型号、是否启用 OpenCL 粗采样及是否开启了 `openclValidateSamples`。
