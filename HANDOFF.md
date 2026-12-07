# RoadWeaver 当前交接

更新于北京时间2026年12月8日。

## 当前结果

0.9.320本轮代码与本地验证完成。代码提交为320c32fb4ced03aabc460df184c41b271bd1abf1，完整任务与各项完成范围见[TASKS.md](TASKS.md)。本轮处理Antigravity报告中的高程覆盖、端点接坡、主次路依赖、运行期原子发布、取消传播、缓存竞态及延迟补建问题，同时完成职责拆分和项目自有注释中文化。

2570项离线回归、89项GameTest及Fabric构建通过，跳过、中止、失败均为零。另有26项Python测试、25份独立API文件和82份资源契约检查通过。最终JAR通过独立API验包，最终源码在空白排版修正后重新构建通过。

真实高山整路平缓贯通尚未复测，隔离服保持用户指定的暂停状态。F1至F4的整路、性能、客户端及整包组合任务保留在TASKS。

## 成品与证据

- 当前成品为fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.320.jar。
- JAR大小为7869133字节，SHA256为bc64e8712d9191dc4f37f1dc6dab75f2ebcb16e7b9fb3c0dbc8b687432237ccb。
- 冻结副本位于D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\frozen\roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.320.jar，对应.release.json记录源提交、源文件摘要、测试结果和日志摘要。
- 当前发布清单为build/validation320/release.json。完整回归与GameTest日志为build/verification-09320.log，最终打包日志为build/verification-09320-package.log，Python及旧版契约检查为build/verification-09320-python.log。
- 中文正文检查覆盖777份生产Java中的3425份附着Javadoc，全部含中文。独立英文说明扫描已覆盖生产、测试、脚本和OpenCL内核，必要类型名称、技术标识及测试输入保持其语义。
- 生产有效代码从112044行降到110835行，净减1209行，其中导入净减1401行，其余有效代码净增192行。纯注释行净减3817行，物理行净减5204行。统计见build/source-metrics-09320.json，起点为8810bdfb07ef438b54f901ad1fa91eb5a353a8eb。

## 当前代码入口

- InitialGenManager负责开局生命周期，InitialRoadGenerationCoordinator负责预热、逐路生成、修复与发布顺序，InitialPlanWaiter保留原兼容入口。
- Road负责单路生成编排。ConstructionRepairFinalizer保留施工修复后的高程并重整跨度，RoadStructureFinalizer处理最终结构碰撞、局部绕行和原走廊恢复。
- RuntimeRoadJunction持有单次合并候选，NetworkJunctionDependencies按实际几何核对主次路依赖，RoadChunkStore.commitJunction在主路未被并发改写时原子发布主次路。
- PlanningWorkState按世界与任务实例管理动态规划占位及保护缺口提示，UnknownEndpointApproaches汇总完整端点接近样本。失败采样不以零高度参与协商。
- RoadPlanConsistencyService为开局和运行期共用高程整理入口。默认仍使用LEGACY连续求坡，DP和AB由显式模式及观测开关进入。
- BridgeSegmentPlanner与BridgeSegmentPlannerNew分别参与程序化桥和模板桥路径，保留现有名称与调用契约。

源码注释说明当前职责、输入输出、线程要求及失败副作用。删除重复历史尾注、错位Javadoc、重复高度协商、无引用灯笼回退类和恒定批准状态。外部API位于独立plaincraft-worldgen-api仓，保持既有存档与配置边界。

## 仓库与历史基线

- 工作区为D:\云游四海-Mod源码，新版主仓为roadweaver-next。
- 旧版整合包仓为roadweaver，功能对照固定提交2c6547a683f6219a5b7c9c4d9f871a77cf3751e0。
- 原版参考为RoadWeaver原版仓库，关联模组为streams-reflowing-src、plaincraft-great-wall、tanshugetrees及plaincraft-worldgen-api。
- 0.9.319代码提交为89a0d9efb00777cb05a3549f9924405b21903b32。历史2553项离线回归、89项GameTest及成品摘要保存在build/validation319/release.json，原冻结件保留。
- 正式客户端安装版本本轮未核对。

## 隔离服恢复范围

隔离服由用户暂停，本轮完成代码及本地验证。既有目录为D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\server，历史端口25589。

恢复时核对现场活动进程、测试助手与实际冻结成品，再检查E17、E1、E18、1056及岩浆线。旧助手额外反射requireFinalFootprint的行为与默认旧式发布路径有差异，应按实际生产入口判断道路。

Q1已有真实寻路正反例，Q4按手绘入口调用契约排除。Q2保留未发布借道的原边补救资格，Q3清理提前返回及跨任务占位。Q5继续保留极端山地整路未确认范围。

## 本地验证入口

使用JDK21和Gradle8.8，Java统一LF。代码修改按实际影响选择验证，完整入口如下。

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
& 'C:\Users\18364\.gradle\wrapper\dists\gradle-8.8-bin\4u0rgm4geyrm56fyhoco0c9in\gradle-8.8\bin\gradle.bat' :common:roadJUnitRegressionSuite :fabric:runGametest :fabric:build --daemon --console=plain --dependency-verification=off
python -m unittest discover -s scripts/parity -v
python -m unittest discover -s scripts/evidence -v
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api
```

common:test排除了完整套件，离线验证使用roadJUnitRegressionSuite。核对真实测试计数、退出码、GameTest XML及构建结果。

## 历史索引

- [截至0.9.319的完整交接](docs/archive/HANDOFF-2026-12-07.md)保存历版根因、坐标、回传及证据摘要。
- [截至0.9.319的原任务记录](docs/archive/TASKS-2026-12-07.md)保存原任务表及未决实机范围。

历史版本判断与活动任务按当时上下文解释，当前任务状态以TASKS为准。
