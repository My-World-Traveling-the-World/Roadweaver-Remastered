# RoadWeaver 当前交接

更新于北京时间2026年12月8日。

## 当前目标与下一批工作

用户要求整体推进功能修复、代码精简、项目结构和注释整理。完整顺序、报告17组问题、5项疑点及各批完成条件集中在[TASKS.md](TASKS.md)。每批功能修改同时整理相关代码和注释，跨模块结构调整另分可检查的提交。

下一批从TASKS的A1开始，核实并修复施工高度被重新求坡覆盖的问题，接着核对端点采样和桥隧接坡。B批重点处理错误回退对象、并排改线身份和主次路依赖。

此次仅整理任务与文档，功能修复和生产代码整理均待执行。Antigravity报告的静态结论需要针对性回归，部分归因与修法已作纠正。例如缺失完整结构快照会抛异常，规划缓存的三维键与道路二维所有者键需要按用途对齐。

## 仓库与证据

- 工作区为D:\云游四海-Mod源码，新版主仓为roadweaver-next。
- 旧版整合包仓为roadweaver，功能对照冻结提交2c6547a683f6219a5b7c9c4d9f871a77cf3751e0。
- 原版参考为RoadWeaver原版仓库，关联模组为streams-reflowing-src、plaincraft-great-wall、tanshugetrees及plaincraft-worldgen-api。
- 当前行为基线为0.9.319，源码提交89a0d9efb00777cb05a3549f9924405b21903b32。版本记录2553项离线回归、89项GameTest、Fabric构建和API验包通过。
- 该版受测源码、日志及成品摘要见build/validation319/release.json，日志build/verification-09319.log。JAR大小7848966字节，SHA256为2025392bcbeedc1920c963a59f1eb507d2962ba31fdc1e26ce813b1c5b654a8e。
- 成品位于fabric/build/libs，既有冻结件位于D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\frozen。归档和审计目录中保留历史输入与原始证据。
- 正式客户端最近记录为0.9.160，该信息来自历史交接，实际安装版本尚未重新检查。

## 已交付能力与重新打开的问题

0.9.315～0.9.319默认接回旧式连续调坡，DP和AB由显式开关选择。此前已修复部分合并失败弃路、延迟施工尝试次数丢待办、去抖失败未恢复快照及最终处理单路异常拖垮整批等问题。

2026年12月8日新增审查指出，高度修复可能被后续重算覆盖，合并原稿与候选身份存在混淆，主次路在部分成功时缺少依赖联动。取消传播、端点采样、路径缓存和补建队列也有具体待办。既有本地测试记录继续作为当时证据，这些新问题的复现与修复尚未完成。

真实高山整路平缓贯通仍待确认。规划通过、落盘、区块完成、整路实际通行分别记录，保护缺口按实际断开处理。

## 隔离服状态与恢复事项

隔离服由用户主动暂停。代码审查、重构与本地验证正常推进，真实路线测试待用户恢复隔离服后执行。

既有隔离目录为D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\server，历史使用端口25589。启动前按现场核对活动任务、进程、冻结成品及当前测试助手。旧助手额外反射requireFinalFootprint的检查与默认旧式发布路径存在差异，恢复测试时需对齐实际生产行为。

0.9.312历史任务曾因Harness重启中断，0.9.315派单曾在执行前失败。历史会话、任务编号和证据位置保存在下方归档。恢复时结合现场核实，避免把旧结果当新版本运行结果。

## 工程与验证入口

保留存档格式、有效配置和外部API契约。Java使用LF。文件拆分以职责和实际依赖为依据，现有架构守卫继续约束修改。具体注释规范和结构任务见TASKS。

现有求解相关包的职责如下，生产入口是否启用某个算法由实际配置和调用方决定。

| 包 | 当前职责 |
| --- | --- |
| metric | 地形与障碍的度量、代价场及快速行进求解。 |
| topology | 道路节点、测地距离矩阵和连接集的选择。 |
| band | 候选曲线的带状优化与平滑结果。 |
| pipeline | 求解阶段编排、路网产物与候选质量比较。 |
| bridge | 将采样与既有业务接口适配到求解层端口。 |

使用本机JDK21和Gradle8.8，完整行为修改的验证入口如下。

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
& 'C:\Users\18364\.gradle\wrapper\dists\gradle-8.8-bin\4u0rgm4geyrm56fyhoco0c9in\gradle-8.8\bin\gradle.bat' :common:roadJUnitRegressionSuite :fabric:runGametest :fabric:build --daemon --console=plain --dependency-verification=off
python -m unittest discover -s scripts/parity -v
python -m unittest discover -s scripts/evidence -v
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api
```

common:test有排除设置，离线完整验证使用roadJUnitRegressionSuite。核对命令退出码、测试真实计数、GameTest XML及BUILD SUCCESSFUL。纯文档整理按链接、完整性与归档校验。

小提交精确列出文件并同步更新TASKS与当前HANDOFF。原始日志、审计副本和冻结件按用途保留，详细历史已有以下原文归档。

## 历史索引

- [截至0.9.319的完整交接](docs/archive/HANDOFF-2026-12-07.md)保存历版根因、坐标、回传、成品和源码摘要，原文逐字节归档。
- [截至0.9.319的原任务记录](docs/archive/TASKS-2026-12-07.md)保存原18项工作表及未决实机范围，原文逐字节归档。

当前任务状态以TASKS为准。历史中的版本判断、并行安排、活动任务和相对证据路径按当时上下文解释，仓库证据路径从仓根解析。
