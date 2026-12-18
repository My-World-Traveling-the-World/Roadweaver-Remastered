# 测试与回归指南

RoadWeaver Remastered 的测试体系分为 **离线 JUnit 核心回归**、**Fabric 平台/打包对照测试**、**真实服务端 GameTest**、**Python 契约与证据工具** 以及 **Windows 两阶段校验脚本**。

---

## 1. 核心回归套件（`:common:roadJUnitRegressionSuite`）

> ⚠️ **注意**：`common/build.gradle` 中标准 `test` 任务通过 `exclude '**/*'` 禁用默认扫描，并显式依赖自定义的 **`roadJUnitRegressionSuite`**（`JavaExec` 入口 `net.shiroha233.roadweaver.RoadJUnitRegressionSuite`）。执行测试请直接运行该任务或 `:common:test`。

```powershell
# 运行完整的 3400+ 项离线 JUnit 回归（含算法、持久化、路由、配置一致性与架构守卫）
./gradlew :common:roadJUnitRegressionSuite

# 若在非 Windows 环境跳过 Windows 文件共享锁用例，可传 --portable 参数：
./gradlew :common:roadJUnitRegressionSuite --args=--portable
```

通过标准：输出必须包含且仅包含一条完整摘要：
`RoadJUnitRegressionSuite: PASS tests=<N> skipped=0 aborted=0 failed=0`（`N > 0`）。

### 常见定向离线回归 / 基准任务

`common/build.gradle` 还登记了多项独立 `JavaExec` 定向任务，例如：
- `:common:routeSmootherRegression` / `routeCodecRegression` / `routeSegmentMapperRegression` / `routeRoadDataPatcherRegression`
- `:common:structureAvoidanceRegression` / `roadDataValidatorRegression` / `roadWholeFlowSimulation`
- `:common:savedRouteProfileReplay` / `savedTerrainExport` / `sharedTopologyReplay`（可通过 `-PrqArgs=...` 传参）
- `:common:coarseLaneCountBoundary`（GPU 粗采样 lane 显存边界测试）

---

## 2. Fabric 平台测试与 GameTest

```powershell
# 1. 运行 Fabric 平台 JUnit 测试（会先执行 :fabric:remapJar，对照真实 Diorama 发行包验证 Mixin/反射）
./gradlew :fabric:test

# 2. 仅编译真实服务端 GameTest 源码（快速验证编译兼容）
./gradlew :fabric:compileGametestJava

# 3. 启动独立服务端运行完整 Fabric GameTest（报告输出至 fabric/build/reports/gametest/results.xml）
./gradlew :fabric:runGametest
```

---

## 3. 一键两阶段校验脚本（Windows PowerShell）

仓库根目录提供了 `verify.ps1`，按顺序严格检查：
1. `python scripts/audit/check_source_sizes.py`（全语言源码 `<= 1000` 有效行守卫）
2. 阶段 1：`:fabric:test :fabric:compileGametestJava`
3. 阶段 2：`:common:roadJUnitRegressionSuite`（带守护进程连接故障有限重试，不误杀宿主 Java 进程）

```powershell
.\verify.ps1
```

---

## 4. Python 契约与证据工具测试

GitHub Actions 工作流（`.github/workflows/contract-check.yml`）会在每次 `push` 与 `pull_request` 自动运行以下检查：

```powershell
# 1. 冻结旧版 API 与资源契约校验（需提供 PlainCraft-Worldgen-API 路径）
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api

# 2. 契约工具单元测试（含故意破坏负例）
python -m unittest discover -s scripts/parity -v

# 3. 性能回填与路线证据汇总工具测试
python -m unittest discover -s scripts/evidence -v
```

实用性能汇总脚本（配合运行时 JVM 诊断日志使用）：
```powershell
python scripts/evidence/summarize_backfill_timings.py <服务端日志路径>
```
