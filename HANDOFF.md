# RoadWeaver 当前交接

更新于北京时间2026年12月10日。

## 当前结果

第二份Antigravity审查的R1至R5代码任务已在1c1cd360基础上完成。32个D类编号及DEL-01至DEL-07已逐项复核，确认问题完成修复，报告误判和保留设计已记录在TASKS开头。开发版本仍为0.9.321。

道路主链修正末次锁高、去重后借道站号、主次路实际支撑、完整路幅水下隧道顶板、改线快照、最终占地及隧道角色次序。道路与连接接纳后再准备沿路内容。损坏存储与瞬态IO分开处理，失败隔离保留原件。取消、池关闭、缓存纪元、开局检查点、闲时调度及手绘异步保存补齐对应生命周期。

postprocess归入pathlogic.postprocess，进度与采样遥测归runtime.progress，运行期桥登记归RuntimeBridgeRegistry。铺装八层重载收敛为PaveRequest，求坡使用Options与Request，施工确认归已有确认界面。文件与包注释明确当前线程、状态、坐标和失败边界，移除错位文档和历史叙述。

报告中allOf提前结束、BuildFrame持有世界、当前指纹变化导致NPE及两个菜单重复的判断未按现存缺陷处理。SYSTEM_PRESSURE有实际生成方。开局借道候补保留remaining是原有局修设计，外部路口元数据失配允许忽略，TUNNEL_JUNCTION可随草稿迁移。默认LEGACY及显式DP、AB有真实消费者，公开API按兼容保留。手工连接继续保持三维身份契约，具体依据见TASKS。

2741项离线回归、102项本地GameTest、7项Fabric测试及构建通过，跳过、中止、失败均为零。26项Python、25份API源码、82份资源契约及成品独立API验包通过。56组密度图反射别名逐项对照当前Fabric映射，错误为零。完整日志build/verification-remaining-delivery.log，最后注释修改后的源码验证build/verification-remaining-source-final.log。

生产Java有效代码从105865减至105406，净减459行，纯注释净减561行。生产文件793至810份，包含新增职责及包文档。最大生产文件RoadMapScreen为767有效行。1323份维护代码最大970行，均满足千行约束。统计build/remaining-final-audit/metrics.json及build/verification-remaining-final-sizes.log。

全量1256份Java及自有脚本注释语言检查通过，内核机器替换标记和第三方包装器原说明保留。相关调用链与报告命中注释已核对语义，语言扫描不能证明所有文件逐字语义审查完成。ThreadPoolManager保留统一池所有权，局部搜索与桥梁已有组件继续承担实际职责，较长入口依后续实际变化再评估。

代码阶段本轮确认项已完成，真实长路贯通、客户端窗口、正式混淆包组合、旧档与完整性能继续归T5。隔离服按用户要求暂停，本地验证尚不能证明所有真实长路平缓贯通。0.9.321同名开发JAR已随构建更新，发布件、推送与新版本发布按各自任务执行。完整逐项状态见[TASKS.md](TASKS.md)。

本次开发产物位于fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar，SHA-256为fad927b4d93e692a49330a4419f29aceb1fd4a01f1e1fd1f1afb4702deb1013b。下文历史发布摘要仍对应各自冻结件。

## 较早批次记录

以下保存各批实现与当时验证结果，当前状态以本文开头及TASKS开头为准。

当前以Antigravity报告基线e23a1f4c推进T1至T5。T1至T3已记录批次完成，T4最新完成精确采样文件缓存与线程池预算清理。2720项离线回归、102项本地GameTest、7项Fabric测试及构建通过，日志build/verification-t4w-complete.log。生产Java有效代码105943行，相对审查基线净减4729行。1303份维护代码均不超过1000有效行，最大979行。真实整路、客户端、旧档与完整性能仍归T5，隔离服暂停。

ThreadPoolManager清理五处Throwable兜底，局修首次建池的致命预算错误向提交方传播，两个实际提交反例在修改前失败。普通可选提供方故障仍由API边界隔离，两个正例实际完成任务。删除四个私有转发或恒定容量方法，修正角色视图、物理池和地图线程中文契约。135项定向及完整验证通过，生产有效代码净减31行。

FileBackedAccurateSampleStore由624至341有效行，瓦片覆盖和正文归SparseAccurateTile，格式校验与压缩归SparseAccurateTileCodec。五个实际操作阶段、31份文件字节摘要一致，新旧实现交叉读取通过。10项文件与关闭并发检查、88项采样链检查及最终完整验证通过，本批生产有效代码净减3行。线程池配置兜底、私有转发与历史说明已完成本批整理，两批合计净减34行。全仓中文注释语义仍按实际调用链逐文件复核，RuntimeLoadPolicy的过时死锁下限及历史预算说明继续核对。

RoadSnapshotFiles负责聚合NBT、索引与派生分片读写，RoadChunkStore保留事务锁、台账、降级恢复和内存快照发布。主文件750至464有效行，文件层311行。拆分前后十个真实存储操作阶段、126份文件字节摘要相同，63项定向和最终完整验证通过。文件格式与提交次序由实际对拍及已有故障回归覆盖。

InitialRoadGenerationCoordinator主流程按准备、预热、生成和发布拆分，主文件412至144有效行。InitialRouteWaves收集首轮和局修结果，删除固定单档策略下不会执行的多档分支。局修失败保留首轮纵断面拒绝，成路和失败分开计数，结果冻结不覆盖已选择借道。InitialTaskSubmissions为道路和高度预取统一提交失败清理，包装致命预取错误向外传播。

本轮开局阶段十六项新增回归、134项定向检查与完整验证通过，五个错误分支反例在修复前失败。随后分片存储拆分沿用已有正式回归，两批生产有效代码合计净增31行，纯注释净减64行。26项Python与独立API、资源契约通过，全仓中文注释语义及其余实际调用链长方法仍继续复核。

缺稿连接原先也会被下一轮过滤，扩域无法补齐，部分成功路径的走廊快照也曾被跳过。AdaptivePlanningSession按实际缺稿与成功结果推进，十、十一参数交接收为零、一参数。InitialRoadBatchPublisher分离合并、终验、入库和沿路内容，修复提交中断遗留在途任务及停服拒绝入库后空成功。六项新增回归中五个错误分支反例在修复前失败，完整验证日志build/verification-t4r-complete.log。

StructureFileCodec接管文件格式与IO分类，StructureScanWindowTracker统一两份扫描认领逻辑，规范化入口补全旧档字段后清理业务重复判断。RoadSnapService的世界查询与线程池调度归入已有StoredRoadJunctionCoordinator，原公开入口继续委托。十项新增兼容检查覆盖旧窗口键、超时边界、JSON往返和瞬态字段，129项定向及最终完整回归通过。

本轮两批生产有效代码合计净减4行，纯注释净减171行。26项Python、独立API与资源契约通过，全量Java英文说明注释扫描为零。异步总计时随会话创建从既有连接读取后开始，各阶段继续单独累计。逐波生成与分片存储整理记录见本文开头，完整注释语义仍继续复核。

RuntimeGenerationBudget共同核算普通和闲时在途数，Permit归还绑定原预算且仅生效一次。任务持有原计数器，闲时认领绑定原生命周期表及任务，结果完成或取消统一释放登记。两类闲时提交已合并，旧任务夹具使用真实任务，生产接线守卫覆盖两个runAsync入口。十二项新增回归与已有生命周期检查覆盖刷新、调容、取消及迟到交接，两个原始反例均在修改前失败。

InitialFinalRoadProcessor持有单路终验环境，分阶段交接合并修复、发布几何、水域、结构和角色收尾。主协调171行缩至18行，既有原路回退、保护缺口及缓存清理回归通过。最终完整验证及26项Python、独立API和资源契约通过，本轮生产有效代码净增63行。

RoadTaskExecutor的tick由111行缩至54行，手绘优先计时和任务提交各有独立阶段。清理四处重复配置兜底及三处调用依赖的手绘查询包装，修正优先时限日志和历史注释。并排改线真实入口的两个包装异常反例在旧实现失败，修复后80项定向及完整验证通过，本批生产有效代码净减50行。

ConstructionStationWork主入口约218行缩至55行，桥梁及同步铺装各自独立。隧道和铺面失败在进入岸边路牌、路灯阶段前结束本站，原失败反例复现后通过。冻结旧循环的四模式、二十四分批实际事件对拍继续保留，删除重复源码快照和文本替换断言，补齐区块原引用、桥梁脚底高程、四阶段临时缺列重试检查。57项定向及完整验证通过，本批生产有效代码净减23行。

SegmentPavingWork承担实际一站施工，铺装方法246行、17参数缩至168行、5参数。流体检查、路基准备与逐列落块按原顺序执行。PavingMaterials统一人工与自然路选材，保留每站群系缓存及随机消费位置。SegmentPaver继续提供原入口和纯铺面几何。39项定向检查及完整验证通过，本批因实例状态和职责声明新增67有效行。

ProfileRecoverySession已接管候选恢复次序，递归十参数缩至四参数，协调方法196行缩至151行，候选完整路幅复核独立。原锁高作用域、平台额度和已验收剖面的递归交接保留。失败回调的直接和包装取消、短剖面中断后成功返回三个反例先复现失败，修复后56项定向及完整验证通过。两批生产代码合计净增97行。

VillageLandingSearch持有一次搜索环境，接管村口候选、湿口及草稿检查点。粗搜索主候选方法由228行缩至168行，山腰、地表绕坡、局部接坡各有独立入口。CoarseClimbSplice迁入同名文件。两个平面搜索中断反例先复现失败，修复后与相关100项定向回归通过。端点未解析计数及河流超时注释按实际语义重写。

LocalRouteSearch已使用Window和Constraints传递搜索范围与施工约束，多层重载收敛为六和七参数入口。采样点枚举归Bounds，水价归WaterCostModel.LocalCosts，删除三处配置读取Throwable兜底，搜索主体381行缩至295行。短路线候选验收被中断仍返回成功的反例先复现失败，修复后完整验证通过。局部改线本批接口与水价整理完成，TargetYComputation、SegmentPaver、RoadProfileRecovery等长方法和全仓注释语义继续按实际阶段核查。

目标高程本批将锁高交给EndpointProfileOps，复用原有BoundaryLocks，并将相邻站与桥岸跳变日志归入TargetProfileDiagnostics，主方法345行缩至209行。SurfaceGradeLimits删除两层配置兜底，移除零引用的村庄容忍常量及两个测试转发包装。66项定向回归与完整验证通过。当前方法清单为build/method-inventory-t4k-all.tsv，后续继续SegmentPaver、RoadProfileRecovery及施工与运行期长方法，完整注释语义复核仍在进行。

河流局部修复交给实际有界搜索与全路幅校验，废弃误拒预检开关已下线，旧JSON保留其他字段。运行期与闲时共用完整挂接和结果接纳，取消不遗留未接纳道路。保护缺口自测直接核对生产跨度输出。ModeDpBridge与隧道定位共用优先三维的坐标查询，旧档回退与严格规划权限各按契约保留。结构全不选按当前已发现结构导出禁用列表，未来新增结构需按新发现结果重新导出。道路收尾沿用任务的坡限快照。

客户端配置、地图渲染与装饰已补源码复查并修复确认问题，实际窗口操作尚未实机确认。项目自有说明注释中文扫描通过，内核机器替换标记与第三方包装器原说明保留。全量注释语义不能用机器扫描证明，仍按相关文件增量复核。

RuntimeConnectionUpdates集中实际连接表写回与主线程接纳。普通运行期与闲时共用完整生成入口及挂接重试，嵌套分支持有原连接取消身份。迟到、旧纪元和取消结果释放未接纳道路，存储按期望内容撤销以保留并发修改的剖面。自动拓扑按持久接纳记录保留手绘三维边，缺少归属元数据的更旧档案仍需结合实际数据复核。

CoarseTerrainProfilePlanner、LandTunnelSpanExtractor、ProfileCandidateGeometry分别承接粗剖面预检、陆地隧道提取和局部候选几何。独立公开API暂按兼容保留，精采OpenCL和废弃自动规划采样链已清理。各批详细范围及证据见TASKS开头。

T3.1第一批已完成旧式施工修复重复协调、斜桥末次接坡、DP可施工候选保留及整幅支撑平滑修复，已提交dba0cac6。RoadWaterFinalizer拆出水域收尾，桥横断面、桥墩区块归属、涵洞锚点和隧道顶板几何同步修正。2611项完整回归及新增净空角色定向检查通过，91项GameTest、Fabric测试和构建通过，日志build/verification-t3.log、build/verification-t3-role-focused.log、build/verification-t3-gametest.log。首轮新增GameTest夹具缺少几何对象，补齐后全量重跑通过。桥墩高度0统一解释为关闭，界面说明已同步。

T3.2第一批修复反向及重合借道、并排段选择、接缝台阶、裁切锚点、主次路共同提交、空闲取消与补建、删路撤账及普通IO误隔离。StoredRoadJunctionCoordinator接管存量道路校验和事务协调，PlannedPathIo将磁盘互斥移出缓存桶锁。路边待办按世界保存，写入成功后才更新内存去重。2630项离线回归、91项GameTest、Fabric测试及构建通过，日志build/verification-t3b-final.log。旧实现对照的21项中7项反例失败，日志build/verification-t3b-negative.log。生产有效代码净增79行。继续T4清理死代码、文件归属和中文注释，同时复核候选共享高度、运行期回调及自动连接归属。

T4.1及T4.2首批已删除九个不可达精采OpenCL类、七个内核和遗留多根图、插值缓冲。粗采拆为三个资源，每份不足千行，本机RTX4060真实编译并完成三类密度图12列CPU/GPU对照。废弃自动规划采样协议和渲染链已移除。共享地图模型与服务端收集迁至map.snapshot，客户端网络和手绘编辑器归client。修复地图标记即时刷新、两个按键漏注册及手绘提交跨线程清撤销栈。未知端点候选不再永久压低共享高度。2635项离线回归、91项GameTest、Fabric测试与构建通过，日志build/verification-t4ab-final.log。26项Python检查及独立API契约通过，生产Java有效代码净减2358行。剩余跨档状态、Streams语义、API自动接线、本地化和注释整理继续推进，隔离服仍暂停。

T4后续批次已清理中文名称反编译变量及重复资源读取，词表迁为独立数据，22386项名称输出与旧实现相同。补齐跨档附属状态、严格预热超时和取消传播，API自动接线按水平最近已有端点入规划队列。2641项离线回归通过，日志build/verification-t4c-final.log。新增API GameTest首轮把规范化后的连接方向当作错误，改为无向拓扑断言后全部92项GameTest、Fabric测试及构建通过，日志build/verification-t4c-gametest.log。生产Java有效代码继续净减981行。实验链下沉、旧入口清理、基础类型归属、架构守卫及注释语义仍在T4继续。

T4.3新一批完成基础类型与客户端网络桥归位，求解适配包改为solverbridge，离线整网和AB工具下沉测试源集，删除无消费者旧入口及固定关闭的拓扑候补。粗路径、精确路径和挂接查询继续补齐取消传播。架构守卫覆盖common与fabric，合并导入和全限定名识别循环，共用JDK词法器覆盖全部维护Java，收紧陈旧规模白名单，common:test移除重复自测依赖。2640项离线回归、92项GameTest、Fabric测试和构建通过，日志build/verification-t4d-final.log。26项Python与独立契约通过。生产Java有效代码净减809行，全语言1257份维护代码无超过1000行文件。最终施工修复出口、坐标键兼容、通知归属、静态通配调用及注释语义仍继续处理，隔离服保持暂停。

T4.3继续拆出ConstructionHeightRepairer，补齐最终高度修复各出口，新增两项真实入口GameTest。CoordKeys归并坐标布局，旧结构待办文件名经存储边界兼容读取。存储施工通知由平台接线，changed与reopened共同唤醒。1328处跨类静态引用显式限定，29796处绑定前后相同，清理93项无用导入。删除旧就绪测试链等无用入口，两个配置子页共用入口，缺存档重放归独立探针。2647项离线回归通过，日志build/verification-t4e-final.log。旧悬空岩层夹具首轮山体断言失败，补齐夹具列清理和诊断后全部94项GameTest、Fabric测试及构建通过，日志build/verification-t4e-gametest.log。生产有效代码净减248行，中文注释语义和运行期收尾继续推进，隔离服暂停。

0.9.321独立审核修复与本地验证完成。代码提交为ccc3f2314b4c6ba8d57e7bf580c86a9e4f434135，完整任务与各项完成范围见[TASKS.md](TASKS.md)。本轮处理Antigravity报告中的高程覆盖、端点接坡、主次路依赖、运行期原子发布、取消传播、缓存竞态及延迟补建问题，同时完成职责拆分和项目自有注释中文化。

2573项离线回归、89项GameTest及Fabric构建通过，跳过、中止、失败均为零。另有26项Python测试、25份独立API文件和82份资源契约检查通过。最终JAR通过独立API验包，最终源码已通过完整回归、GameTest与构建。

真实高山整路平缓贯通尚未复测，隔离服保持用户指定的暂停状态。F1至F4的整路、性能、客户端及整包组合任务保留在TASKS。

本批为开发提交，build/libs中的0.9.321同名JAR已被开发构建更新。下列摘要对应此前发布清单及冻结副本，后续统一发布时更新版本、证据和冻结件。

## 此前发布成品与证据

- 当前成品为fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar。
- JAR大小为7863566字节，SHA256为f463b5517a82ce6a9e32b8ee74d3867cf071d7089b533fa8a09600b4407356f9。
- 冻结副本位于D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\frozen\roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar，对应.release.json记录源提交、源文件摘要、测试结果和日志摘要。
- 当前发布清单为build/validation321/release.json。完整回归与GameTest日志为build/verification-09321.log，Python及旧版契约检查为build/verification-09321-python.log。
- 中文正文检查覆盖775份生产Java中的3421份附着Javadoc，全部含中文。独立英文说明扫描已覆盖生产、测试、脚本和OpenCL内核，必要类型名称、技术标识及测试输入保持其语义。
- 本轮独立审核在0.9.320基础上，生产有效代码净减163行，其中导入净减14行，纯注释行净减152行。统计见build/source-metrics-09321.json，起点为d3ace5aff9319d78bc99fd3da7b7e36deb623a2a。

## 独立审核结果与适用范围

本轮分别审查结构、注释和正确性，再由主代理按正式调用复核。已修复借道中段漏查、显式DP及沿路工序吞取消、旧档降主洞缺自身快照、旧式坡限开关失效，删除无调用动态规划死链及专用占位。

止水、桥隧DP回写、拓扑、剖面整理和规格诊断的注释已按实现修订，独立回查后再次收准数据所有权与包职责。中文检查通过只说明机器检查范围，尚未逐条完成全仓注释语义复核。

三项DP异常回归与借道、坡限反例均在对应旧代码上失败。旧档主路快照准备按源码契约复核，真实旧档接驳仍待实机。具体问题、排除理由与修改记录见TASKS的独立审核补充。

## 当前代码入口

- InitialGenManager负责开局生命周期，InitialRoadGenerationCoordinator负责预热、逐路生成、修复与发布顺序，InitialPlanWaiter保留原兼容入口。
- Road负责单路生成编排。ConstructionRepairFinalizer保留施工修复后的高程并重整跨度，RoadStructureFinalizer处理最终结构碰撞、局部绕行和原走廊恢复。
- RuntimeRoadJunction持有单次合并候选，NetworkJunctionDependencies按实际几何核对主次路依赖，RoadChunkStore.commitJunction在主路未被并发改写时原子发布主次路。
- PlanningWorkState按世界保存实际修复使用的保护缺口提示，UnknownEndpointApproaches汇总完整端点接近样本。失败采样不以零高度参与协商。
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

Q1已有真实寻路正反例，Q4按手绘入口调用契约排除。Q2保留未发布借道的原边补救资格，Q3清理提前返回的占位，独立审核另删除无调用旧动态入口的占位。Q5继续保留极端山地整路未确认范围。

## 求解层职责

metric提供地形与障碍度量，topology在测地距离矩阵上选择连接，band处理曲率平滑，pipeline编排并比较候选。各层的实际启用由配置和生产调用决定。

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
