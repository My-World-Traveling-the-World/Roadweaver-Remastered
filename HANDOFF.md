# RoadWeaver 当前交接

更新于北京时间 2026 年 12 月 12 日。Minecraft 1.21.1，Fabric，开发版本 `0.9.321`。本轮审查的源码基线为 `6d78037646665099c14ddb39ef04a3072e6f240f`。

## 当前安排

**等待独立审查报告。隔离服和 R7 继续暂停。** 目标是让道路平缓、连续且可施工。J1 至 J7 已有离线回归，J8 仍缺带真实建筑与路网的同目标整路证据，J9 原始 94 份候选已核读。R8 的最终发布包待 R7 后确认。

[当前任务清单](TASKS.md#当前剩余任务与推进顺序)是进度入口。38 项建议中，6 项文档整理已完成，32 项待独立评估。建议先核对风险，再决定改哪些代码。

| 批次 | 入口与回传重点 |
| --- | --- |
| [K2 桥涵与后处理](TASKS.md#k2-桥涵与后处理) · 6 项 | 从 `PathControlSimplifier`、`BridgeMaskTool`、`StraightRoadRasterizer` 追到跨度重建和施工计划。记录首个异常站或下游恢复证据。 |
| [K1 道路几何](TASKS.md#k1-道路几何) · 5 项 | 核对 `BandRouteSolver.fitFlatRoute`、`FlatRouteFit` 与 `SawtoothMetric`。分开测量网格、中心线和落站。 |
| [K3 新旧对照](TASKS.md#k3-新旧对照) · 7 项 | 对照 `SavedTerrainWeightReplay`、`SavedRouteProfileReplay` 与冻结旧仓，注明可比阶段、遗漏输入和失败样本。 |
| [K4 性能与内存](TASKS.md#k4-性能与内存) · 7 项 | 检查 `RoadRouteQualityImprover`、局修候选、精采和跨度复用。给出测量条件、成本或待补测原因。 |
| [K5 结构与注释](TASKS.md#k5-结构与注释) · 7 项 | 按调用者检查职责、异常语义、中文注释和可简化点。对照 [J9 记录](docs/J9-逐文件整理清单.md)复核保留理由。 |

报告按编号记录保留、合并、降级、撤销或转实机的理由。优先给出影响连通或坡度的最小反例，附文件、方法、输入和结果。已有回归能覆盖的条目列出对应测试及其验证边界。新发现另列。等报告回传后更新清单和实施顺序。

## 验证与产物

以下为 `6d780376` 对应的既有构建和回放记录。历史批次详见[归档](docs/archive/HANDOFF-2026-12-12.md)。

- `build/verification-j4-flat-road-final.log` 记录离线 JUnit 3021 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 只完成源码编译。
- 步长 8、五格宽，从 `(0,0)` 到 `(504,200)` 的平地斜路中心线超长从 1.20% 降至 0.08%。615 站降至 505 站，相邻整数站连线仍超长 8.23%，已达到该端点的八邻域下界。见[分阶段长度](TASKS.md#斜路基线)。
- [存档对照](docs/J8-存档地形同输入对照-20261211.md)含 50 对纵断面、120 组参数扫描及五条默认路线。默认路线两条首轮通过、三条局修通过。回放省略结构快照和实际写块。日志为 `build/verification-j8-flat-weight-final.log` 和 `build/verification-j8-flat-final.log`。
- [模板处理器对照](docs/J8-模板处理器对照-20261212.md)记录平原村接驳、山地木材与作物、海滩 36 列高差和四区块 24 种顺序。仍缺结构放置瞬间的地表、水陆与真实调度记录。
- [R7 实机范围](TASKS.md#r7实机待办)包括 E17、E1、E18、1056、岩浆线、同种子整路、实际挖填写块、旧档、客户端、实卡、关联模组及并发峰值。恢复现场资料见[历史记录](docs/archive/HANDOFF-2026-12-12.md#隔离服恢复范围)。

开发包为 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar`，8012085 字节，SHA-256 为 `A0624B536E550A17E9BB64058CDA61BC156F97302D30598E374C63215405C415`。同版本号存在多批构建，核对时使用提交与摘要。

## 当前代码入口

- InitialGenManager负责开局生命周期，InitialRoadGenerationCoordinator负责预热、逐路生成、修复与发布顺序，InitialPlanWaiter保留原兼容入口。
- Road负责单路生成编排。ConstructionRepairFinalizer保留施工修复后的高程并重整跨度，RoadStructureFinalizer处理最终结构碰撞、局部绕行和原走廊恢复。
- RuntimeRoadJunction持有单次合并候选，NetworkJunctionDependencies按实际几何核对主次路依赖，RoadChunkStore.commitJunction在主路未被并发改写时原子发布主次路。
- PlanningWorkState按世界保存实际修复使用的保护缺口提示，UnknownEndpointApproaches汇总完整端点接近样本。失败采样不以零高度参与协商。
- RoadPlanConsistencyService为开局和运行期共用高程整理入口。默认仍使用LEGACY连续求坡，DP和AB由显式模式及观测开关进入。
- BridgeSegmentPlanner与BridgeSegmentPlannerNew分别参与程序化桥和模板桥路径，保留现有名称与调用契约。

说明性注释使用中文，核对当前职责、输入输出、线程、单位及失败副作用。外部 API 位于独立 `plaincraft-worldgen-api` 仓。结构审查优先按职责拆分，单一功能超过千行时记录保留理由及现有测试约束。

## 仓库与历史基线

- 工作区为D:\云游四海-Mod源码，新版主仓为roadweaver-next。
- 旧版整合包仓为roadweaver，功能对照固定提交2c6547a683f6219a5b7c9c4d9f871a77cf3751e0。
- 新仓内有 [16 份冻结参照及 2 份候选原型](TASKS.md#frozenreference-文件名录)，另有 1 份施工事务文本夹具。涉及旧版行为时追到旧仓源码及其依赖。
- 原版参考为RoadWeaver原版仓库，关联模组为streams-reflowing-src、plaincraft-great-wall、tanshugetrees及plaincraft-worldgen-api。
- 0.9.319代码提交为89a0d9efb00777cb05a3549f9924405b21903b32。历史2553项离线回归、89项GameTest及成品摘要保存在build/validation319/release.json，原冻结件保留。
- 正式客户端安装版本本轮未核对。

## 求解层职责

metric提供地形与障碍度量，topology在测地距离矩阵上选择连接，band处理曲率平滑，pipeline编排并比较候选。各层的实际启用由配置和生产调用决定。

## 本地验证入口

以下命令供后续代码修改使用，依赖本机 JDK 21、Gradle 8.8 和已缓存的依赖。独立审查阶段只读，优先查看现有日志。

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
& 'C:\Users\18364\.gradle\wrapper\dists\gradle-8.8-bin\4u0rgm4geyrm56fyhoco0c9in\gradle-8.8\bin\gradle.bat' :common:roadJUnitRegressionSuite :fabric:test :fabric:compileGametestJava :fabric:remapJar --offline --console=plain
python -m unittest discover -s scripts/parity -v
python -m unittest discover -s scripts/evidence -v
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api
```

`common:test` 依赖 `roadJUnitRegressionSuite`。`compileGametestJava` 只编译 GameTest 源码。实际运行归 R7。

## 历史索引

- [截至 6d780376 的完整交接](docs/archive/HANDOFF-2026-12-12.md)及[各批任务与验证记录](docs/archive/TASKS-2026-12-12.md)。
- [截至0.9.319的完整交接](docs/archive/HANDOFF-2026-12-07.md)保存历版根因、坐标、回传及证据摘要。
- [截至0.9.319的原任务记录](docs/archive/TASKS-2026-12-07.md)保存原任务表及未决实机范围。
