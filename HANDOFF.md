# RoadWeaver 当前交接

更新于北京时间2026年12月12日。

## 当前结果

第三份新旧仓对照报告以新版e0ed5873与冻结旧版2c6547a6为基线。综合两份独立算法报告后，按J1至J9持续修复。开发版本仍为0.9.321。本批完成J8跨层候选额度调度修正与J9 F025至F039逐项核读，F020与F024已在前批完成，F021至F023、F032及F036核读后保留。J9已核读44项，其中33项已整理、11项保留，另50项待核读，下一项F040。最新离线JUnit 2930项通过，Fabric GameTest源码编译通过。east BASIC的855/970平台已进入求解并扩展，整路仍因原始23/83坡窗冲突被拒，端点与施工高度检查通过，完整路幅几何检查失败且保留原NBT。west BASIC累计绝对高差54→48，八条非BASIC候选保持通过。隔离服保持暂停，本批源码已使用本机凭证同步GitHub。完整结果见[TASKS.md](TASKS.md)。

本次按联合清单实施J1、J2及J3、J6、J9的首批修改。EXP-5a/b/c所示的合路漏锁、CULVERT与BRIDGE重叠、合法单站TUNNEL被删除已修，正式回归覆盖输入顺序、裁切幂等、旧路加载与固定角色。路口接坡通过已有约束投影固定物理跨度和对端，借道降高遇固定站停止接纳。隔离服继续暂停。

本批继续落实J3的隧道施工配置快照和DP长坡窗口。区块施工取得独立配置，TunnelBuildSettings随单站请求和TunnelPlan传递，预检、灯位、洞体避让、观景拱壳和封水使用同一尺寸。修正洞内路口预检漏掉实际开挖顶层，以及裁切跨度后灯位缓存与实际挂灯站序不一致的问题。新增ProfileGradeWindow与ProfileSlopeLimits，按实际水平距离把GradeCap长坡约束接入DP、施工回落、固定走廊恢复和失败快照，桥面及跨越站不被普通长坡窗口误收紧。

J3的水面、河床、短跨与涵洞净空口径已同施工配置贯通并通过离线回归。J4以方向二次型端点均值和真实边长进行八邻域传播，回溯共用边权，斜向禁行边也缓存为无向边。J5把真实障碍接入弹性带投影，粗步长禁区夹具已验证局部避让；LEGACY与DP共享最终全幅修复和发布校验。

## 本轮验证与产物

### F010至F015前批记录

F010以CandidateSearch归集粗路径候选输入，分开地表、接坡和隧道提示阶段，保留已接纳候选及总预算，补充取消后恢复外层缺坡测量与地形探针作用域的回归。F011以RepairSession和RepairWindow归集结构修复输入，正式入口反例先红后绿，修复地表无路后跳过隧道和硬绕行的问题。5项回归覆盖后续候选、地表成功、全部拒绝、取消及输入不可用，并核对原始路径、端点、拒绝见证和快照恢复。红例日志为build/verification-j9-f011-red.log。

F012将LocalRouteSearch分为单次Search、预算、准备、扩展、接纳及折返检查，水陆两趟及总预算沿用原链路。与9b513e9e原实现144组同输入对拍一致，包含108组普通输入和36组缺列异常输入，66组找到路线。F013以WaterSamples归集全幅水样、采样缓存、地形场及河流会话，新增3项回归分别覆盖冻结桥涵配置后全局变化仍用原快照、完整路幅侧列及湿列统计与中心回退、仅路幅变化触发缓存失效。河流降级与接岸未知列继续沿用原有覆盖。

F014让Road.computeTargetY直接使用所有者世界和配置，最长入口9→7参，同步EarlyTunnelProfileRecovery等正式调用，settleProfile删除未消费配置参数。135有效行候选主事务经核读保留发布、回滚、清理及统计顺序，已有阶段继续共用。F015以RetainedSolve归集单候选锁高求解输入，高度及锁定数组继续原地共享，重试和ThreadLocal嵌套恢复由原有回归继续覆盖。新增2项回归验证下游拒绝不重复求解、下游取消释放锁高作用域。

### 本批验证与交付

F020把代表点、采样、拓扑选边、报告和连接转换分为实际阶段，主方法123→27有效行。默认及影子模式各21组同输入对照一致，新增6项代表点、三维限长与配置快照回归。F021与F022保留短适配入口，修正净空、随机数消费和保护分流说明，可执行令牌一致。F024以本站上下文分开预检、逐列铺装和支撑，外层入口146→14有效行，66条世界读写、随机及台账对照一致。F026把ProfileRecoverySession.solve由143有效行降至12行，F027把RoadStructureFinalizer.finish由181行收敛为4行入口，F028把RoadWaterFinalizer.finish由151行收敛为5行入口，F029把RoadConstructionSafety.prepareRoadGrade由123行收敛为6行入口，单列预检最长22行。F030将限值日志由9参收敛为3参，复用已有限值记录。F031将JunctionBatchCoordinator.connect由147行收敛为9行入口，批次最长定稿阶段44行。F032核读后保留独立区块证据字段，F033将PathFinalizeOps.finalizePath由128行收敛为12行入口，施工高度阶段42行。F034将RoadPathCalculator.inspectConstructionContinuity由104行抽为同包检查器，生产入口4行、最长扫描阶段22行。F035将NetworkReuseMerger.tryMergeOverlappingRun由114行改为7行入口，最长候选解析阶段51行。F036保留33行的影子诊断公开入口，修订影子观测和样条控制点密化注释。F037完成19行指标入口，F039完成8行模式求解入口。J9已核读44项，其中33项已整理、11项保留，另50项待核读，下一项F040。

east平台扩核按真实路幅/洞壳空间簇判断大于十站的增长，同站洞壳按XZ去重后参与争用，原远返腿隔离和共享额度保持。23..83→11..91真实切片及斜坡洞壳反例先红后绿。局搜只有正式地表求坡入口显式启用提示高度延后验收，19站真实父链、2格/4格断坎及旧入口/洞层契约覆盖3项新增执行用例。20个抽取的共列硬筛候选正式求坡后仍有全幅冲突，该筛选保持。

前批完整离线JUnit通过2925项，0跳过、0中止、0失败，Fabric GameTest源码编译通过，见build/verification-j8-handoff-j9-f020-f024-final.log。该批1353份维护代码最大992行。F025批次完整离线JUnit为2928项通过，0跳过、0中止、0失败，并完成Fabric GameTest源码编译，见build/verification-j8-budget-j9-f025-final.log。当时807份生产Java共105389有效行，超8参非构造方法86个，生产双向包依赖29对，1353份维护文件最大992有效行。

同输入15组完整复核中，west五条与east四条非BASIC通过列高模型全幅恢复、端点、施工高度及几何检查，七格窗口均为1/7。west BASIC累计绝对高差54→48，2519站及2644.749长度保持，两次NBT摘要均为cf532251e057339eb8d03b24f92016ed57f04502bfe3216fc5fb31814de95123。extreme五条仍因1273起点报LOCKED_HEIGHT。

跨层预留修复前，855/970候选的剩余22次额度被祖先与当前作用域的候选重复预留。现已按几何候选身份管理兄弟首试额度，平台及锁高引导能够实际运行，Y76试案将核心扩到851..976，总额仍限制48次。使用F025最终代码复放后，east BASIC仍为profile-rejected，首次23/83完整路幅冲突保持不变，拒因为SLOPE_WINDOW要求Y76而接坡上限为Y74。端点及施工高度检查通过，完整路幅几何检查失败，恢复后保留原NBT f45a18235d40f00d4a90385dbf6008859782afaeaaaa5df7ff0a172ea60c5a50。新摘要在build/j8-saved-east-f025-profile/summary.json，日志为build/verification-j8-east-f025-profile.log。该回放仍省略施工准备、结构定稿、自动改良、发布及区块施工，真实世界结果继续归R7与T5。

回放继续使用空显式建筑的列高模型，省略施工准备、结构定稿、自动改良、发布及区块施工。隔离服保持暂停，真实世界效果仍归R7与T5。

### F018与F019前批验证记录

F018以EndpointConnections持有一对道路的吸附与掩码输入，端点候选搜索及拼接各3参，7项新回归通过。F019以Search分开场求解采样与补边，删除12参私有入口，与dab036ac原实现的18组同输入完整路径及水样查询次数一致。J9已处理19项、判保留7项、待核读68项，下一项F020，见[逐文件整理清单](docs/J9-逐文件整理清单.md)。

807份生产Java共105162有效行，较dab036ac净增77行，超8参非构造方法88→86，生产根包双向关系29对。新增取消检查使pathlogic到util导入20→22，单位站显式SpanType使pathlogic到core导入311→312，删除自动造锚使pathlogic到core全限定引用40→38，按实际类型归属更新基线。

完整离线JUnit为2908项通过，0跳过、0中止、0失败，同命令完成Fabric GameTest源码编译，见build/verification-j8-relief-j9-f018-f019-final.log。1352份维护代码符合1000有效行上限，最大CoarseSurfacePreferenceTest为992行，见build/verification-j8-relief-j9-f018-f019-sizes.log。

J8修正投影传播额外峰谷，在同一可行上下包络内切峰或填谷，只接受累计起伏严格下降的候选。west的BAND累计绝对高差44→18，GRADIENT为40→12，八条非BASIC存档候选全部通过列高模型检查，七格窗口1/7。该局部改善未证明全局最小起伏。

BASIC回放漏传正式物理选洞回调，east原CUT_BUDGET已被更正。另修同层显式点锚的单位站误拒，删除仅凭本路线重复XZ自动生成的点锚。新生成草稿可以继续调坡，真实接点与旧档已有锚仍保留原保护语义。最终回放中west旧BASIC已通过整幅恢复、端点、施工高度及七格窗口检查，2519站、长度2644.749、累计绝对高差54。east仍有23/83站全幅冲突，六阶段均零路口锚。下一步是同一空间重叠簇的平台联立，以及局搜硬筛与正式求坡的同候选核对，详见[同输入对照](docs/J8-存档地形同输入对照-20261211.md)。

本轮回放采用空建筑列高模型，复用正式初稿、跨度协调和末尾全幅恢复，略过施工准备、结构定稿、自动改良、发布与区块施工。BASIC已补完整区域CSV，原搜索区各65,536列逐行一致。extreme五组保留1273起点及世界上限320并报LOCKED_HEIGHT。隔离服保持暂停，最终发布JAR继续单列收口。

### F016与F017前批验证记录

该批807份生产Java共105085有效行，较3737cf28净增138行，超8参数非构造方法95→88，生产根包双向依赖29对。该批J9已处理17项、判保留7项、待核读70项，随后从F018继续，见[逐文件整理清单](docs/J9-逐文件整理清单.md)。

该批完整离线JUnit为2882项通过，0跳过、0中止、0失败，同一命令完成Fabric GameTest源码编译，见build/verification-j8-long-grade-j9-f016-f017-final.log。1350份维护代码符合1000有效行上限，最大为CoarseSurfacePreferenceTest的992行，见build/verification-j8-long-grade-j9-f016-f017-sizes.log。隔离服保持暂停。

J8两处长坡问题已修复。前级采用共享真实里程窗口，LEGACY在桥隧、海底、端点和固定高度回座后再次投影到同一施工窗口。固定端点与共享引道用旧式处理前保存的高程，跨度按最终身份重建，海底全幅洞壳上界贯通求解、回退及失败快照。物理隧道回调后和最终交付前继续传播取消。

该批west的BAND七格峰值3/7→1/7，GRADIENT 2/7→1/7，两组端点和施工高度检查通过。BAND为336站、长度355.296、累计绝对高差44，较此前22增加，工程量与平缓指标继续共同记录。三组15条路线中west与east各四组候选有效。west旧BASIC整幅净空冲突，east旧BASIC在旧回放入口报CUT_BUDGET，该拒因已由本批物理选洞回调复核更正。extreme原始起点1273高于世界上限320，五组报LOCKED_HEIGHT，见证保存在摘要。详见[同输入对照](docs/J8-存档地形同输入对照-20261211.md)。

F016将村口搜索归到Approach，最长私有入口12→4参，4项回归覆盖候选、完整路幅干地、既有站序与取消。F017将沿路村庄评分与布局归到VillageSite和StreetLayout，保持随机抽签、左右施工、共享占地、上限及存储顺序，5项回归通过。两文件生产有效代码共减少58行。

J8尚需真实含水与建筑样本、冻结旧版完整后处理、真实写块和精确同时峰值内存。超长稀疏边按采样端距离限坡，完整连续窗口由单位施工站收口，宽弯海底洞壳末次投影尚需专门夹具。R7与T5保持暂停。

### F009及更早批次验证记录

J9的94份初始结构候选已处理F001至F009，判保留7份，另78份待核读。F009以SearchRequest汇总单次搜索输入，SurfaceSearch传递地表原稿、倍率和缺高，RemainingCost保留原估价公式。Search分开19行编排、17行预算、27行候选接纳、28行邻格检查及78行列内高程展开。删除无调用的11参私有转发，地表入口9→7参，移除坡限入口吞Throwable的兜底，限幅公式沿用原值。方向顺序与搜索阶段的说明同步改为准确的中文职责。

807份生产Java共104923有效行，较dadc6198净增84行，来自显式搜索状态及阶段边界，超8参数非构造方法111→107。CoarseHeightAwarePlanner为649有效行，生产双向依赖29对。显式持有禁区及巨树掩码使导入引用planning到pathfinding为54→55、pathlogic为36→37，按实际所有者更新基线。下一项为F010粗路径候选编排，见[逐文件整理清单](docs/J9-逐文件整理清单.md)。

完整离线JUnit为2827项通过，0跳过、0中止、0失败，GameTest源码编译通过。dadc6198原搜索实现与当前实现完成104组同输入对照，57组有路线，路径、接纳顺序、展开数、追加额度和缺采边数一致，夹具位于忽略目录build/f009-replay。证据为build/verification-j9-f009-final.log及build/verification-j9-f009-diff.log。1344份维护代码满足1000有效行上限，最大992行，见build/verification-j9-f009-sizes.log。隔离服保持暂停。

F007让正式隧道条件体积枚举使用TunnelPlan、方块查询和访问者三参数，公开9/11参重载继续兼容显式值。F008将实际施工移至同包TunnelSectionConstruction，按洞内清空、壳层、封水及照明执行，删除两个零调用包内转发。该批生产净增34有效行，超8参数非构造方法112→111。

J8保留此前三个存档区域的45次新旧真实寻路和15组原始路线体积对照。已有savedRouteProfileReplay将west五种原始输出共用新版正式精采修坡、求高、跨度协调和最终角色入口。BAND原始离散峰值3.536，后处理候选降至1.0，累计绝对高差86→22、长度275.301→354.125。跨度协调曾得到一段隧道，末次明挖安全复验后转为路堑。BAND、旧BIDIRECTIONAL、GRADIENT和PF通过候选检查，旧BASIC在155与162站仍有整幅净空冲突。

五份候选NBT已按正式CODEC复读并完成共同评分和体积枚举，BAND可能施工体积8873块，其余四组为56925、9813、9897及9926块。输入为同一列高模型、宽度5、默认配置和空显式结构，旧搜索的4格末端容差及BIDIRECTIONAL起点改高均如实记录。此次后处理共同使用新版实现，冻结旧版各自完整后处理、严格端点、含水及建筑样本、真实写块和整路平缓体感继续列入J8/R7。数据、摘要、限制及重跑命令见[存档地形同输入对照](docs/J8-存档地形同输入对照-20261211.md)。

本批追加east五组相同后处理和体积评分。四组通过候选检查，旧BASIC在485/632站仍有整幅净空冲突。BAND长度272.189→287.345、累计绝对高差6→7、离散峰值0.200→0.707，末端由78抬至79。BAND候选可能施工体积8291块，五组枚举完整，五份NBT两次输出摘要一致。严格端点、extreme、含水与建筑、旧版完整后处理和实际施工效果继续保留，模型与数据见上述对照文档。

JDK21完整离线JUnit为2827项通过，0跳过、0中止、0失败，同一命令完成GameTest源码编译，日志为build/verification-j8-j9-f007-f008-final.log。全部1344份维护代码满足1000有效行上限，最大992行，日志为build/verification-j8-j9-f007-f008-sizes.log。east结果为build/j8-saved-east-profile/summary.json及五份NBT，正式复跑及共同工程量日志为build/verification-j8-east-profile-objective-final.log。隔离服保持暂停。

以下保留上一批产物和更早的验证记录。

本批J8新增`sharedTopologyReplay`，两边读取冻结旧仓导出的同一份12组点位JSON，输入SHA-256为`3287af33564d2da8504c8540dfb38974177b661c9269ff9e23ecc6245a4d309a`。2048/768格两档主边上限共168次回放。旧六拓扑通过真实工厂调用，新版通过正式`PipelinePlanner.plan`注入平坦零高地形，日志记录实际类加载来源。两档下新版与旧MST逐组连通分量均一致，分别12/12与7/12组连通，各9/12组选边摘要相同，其余3组选边不同，每档12组的新版总边长平均增加3.540格，单组最大增幅0.323%。全部结果无超长边。点位、主边上限及主拓扑阶段统一，旧策略的度数/夹角/交通目标与新版8格测地离散分别由对应实现消费。后续补连、真实地形、定稿道路和施工配对仍在J8/R7。

J9将模板桥内部9参数施工入口收为访问端口与`PlacementRequest`两参数，施工链直接传递本站请求。投影边界归`ProjectionBounds`，预测共享数据归`TemplateProjection`，实际世界读写移至同包`WorldTemplateBridgeAccess`。模板桥文件602→570有效行，世界适配器49行。中文说明按当前配置、区块归属、桥台回退与投影职责重写。生产超8参数非构造方法125→123，803份生产Java共104640有效行，较`17f1224d`增加15行，生产双向依赖29对。

完整离线JUnit 2816项通过，0跳过、0中止、0失败，日志为`build/verification-j8-j9-topology-template-final.log`，同一命令完成GameTest源码编译。1337份维护代码符合1000有效行上限，最大992行，见`build/verification-j8-j9-topology-template-sizes-final.log`。新增回归覆盖拓扑覆盖率与连通差异、插入节点、反向重复边及正式回放入口。站点事件与随机消费、模板桥负坐标跨块落块、保护拒建、配置快照和取消回归通过。隔离服保持暂停。

上一批程序桥写块拆至同包`ProceduralBridgeConstruction`，持有本站映射后几何、配置、材料和区块归属。共享甲板及中心灯几何与接岸铺面仍由`BridgeBuilder`提供，铺装工作对象直接接收已有`PaveRequest`。程序桥消除6个超8参数方法，铺装构造器由10参降为3参。生产Java为802份、104625有效行，较`05506b89`净减31行，超8参数的非构造方法131→125。拆分重复导入已按文件核对，29对生产双向依赖保持原基线。

上一批完整离线JUnit 2813项通过，0跳过、0中止、0失败，日志为`build/verification-j9-bridge-work-delivery.log`，同一命令完成GameTest源码编译。新增落块回归覆盖桥面高度、桥身/桥墩相位、护栏、跨块裁切、弯桥一次映射与接缝、侧清起算层，并替代两项源码字符串守卫。1331份维护代码全部不超过1000有效行，最大992行，见`build/verification-j9-bridge-work-sizes.log`。隔离服进程数复核为0。

J8已直接复跑冻结旧仓真实六拓扑的出厂入口，48组点场、288条结果全部产出，日志为`build/verification-j8-legacy-six-topology.log`。点场由固定种子20261015生成，包含均匀、聚簇和抖动网格，边长8192，沿用2048格主边及1536格补连上限。逐入口连通组数、点覆盖率、参数与重跑命令已写入TASKS。明细为`build/j8-legacy-six-topology.csv`，SHA-256为`6cd44c20dab065feaca37c4710760b27f2dd2d43deda5e6194cec856de72cdf3`。本批共享12组点位已补齐主拓扑比较，后续补连、匹配定稿道路及同目标整路比较仍待继续。冻结旧仓HEAD及干净工作区已复核。

上一批施工请求整理及J8内存观测通过JDK21离线JUnit全部2810项，0跳过、0中止、0失败，日志为`build/verification-j8-j9-construction-memory.log`。该命令同时完成`:fabric:compileGametestJava`源码编译。全语言1330份维护代码均不超过1000有效行，最大992行，见`build/verification-j8-j9-construction-memory-sizes.log`。站点回放新增核对请求中的脚底高程、配置、材料、区块归属、拒建记录和明挖/洞身模式，冻结分支保持独立。隔离服继续暂停。

J8测量入口新增`--measure-memory`。累计分配可覆盖JVM全部平台线程，堆池峰值和记录每次真实搜索期间的JVM堆用量上界，包含原有存活对象。两项分别输出为`jvmAllocatedBytes`和`heapPoolPeakUpperBytes`，关闭观测时输出`-1`。原始路线结果在开关两态下由正式BAND命令回归核对一致，精确同时峰值、堆外及GPU内存继续待测。

新旧真实寻路的内存观测已完成，每策略16种子三轮共48次。日志为`build/verification-j8-search-memory-band.log`与`build/verification-j8-search-memory-legacy.log`，均使用同一测量类及JDK21.0.5。旧BASIC、BIDIRECTIONAL、GRADIENT、PF和新BAND的全JVM平均分配为22.480、25.830、27.090、31.770、14.500MiB，最大堆池峰值和为231.86、235.87、251.88、267.91、385.39MiB。堆池峰值和包含对应运行时原有存活对象，各策略保留自己的目标与预算，观测范围限于本组合成样本。

模板桥的净空、灯距和桥墩已接入`PathFeature`的本片段配置，经生产施工适配器传递。回归覆盖全局与捕获配置相反、墩距及墩深，以及模板世界适配器实际清理2格/6格净空。桥梁测试共用一份内存世界边界。修正`DenseFmmReference`的连续回溯、方向量化和Godunov过时说明，清理求坡及施工体积类的迁移流水账。上一批完整离线JUnit 2809项通过，0跳过、0中止、0失败，日志为`build/verification-j8-j9-all-delivery.log`；前两轮2808项通过记录见`build/verification-j8-j9-template-delivery.log`及`build/verification-j8-j9-all-final.log`。本轮未运行GameTest或隔离服，开发JAR仍为此前产物。

J8共同回放现支持原始路线的单位站与完整路幅投影，以及实际道路NBT、匹配地形CSV、指定配置与障碍盒。持久模式读取正式编解码器保留最终高程和跨度，主施工体积按三维并集统计，落块检查带单列。种子0、宽5、默认配置的原始地表投影，旧PF/新BAND分别为11209/6384列、67254/38304个主施工体积方块，地层交集22075/10439、水体交集54/1828。回放采用高度柱模型、程序桥模板兜底和实心块默认读口，输出记录模型范围；实际模板、洞内空腔、挖填及整路通行仍待配套世界数据与实地施工核对。六项回放回归覆盖路肩、去重、水层、定稿高程、缺口及缺样，另补持久模式完整命令入口的地形/配置/障碍文件连用。

跨仓`sharedSearchBenchmark`用同一个测量类分别加载旧仓真实四种寻路器和新版BAND，旧仓通过`scripts/audit/shared_search_benchmark.init.gradle`追加入口，无源码改动。JDK21.0.5、step4、端点(64,64)至(960,960)、宽1，预热16次、16种子三轮重复，每策略48次。首次测量BAND中位39.320毫秒、调用线程平均分配13.000MiB；旧POTENTIAL_FIELD为202.300毫秒、31.770MiB，其余三策略及P95、非空路径次数见TASKS。本次只计真实`findRawPath`调用，地形创建和质量统计在外，各策略保留自身目标和预算。调用线程分配量与原始路径非空的含义限定在该测量范围。日志为`build/verification-j8-search-benchmark-legacy.log`和`build/verification-j8-search-benchmark-band.log`，额外复跑见`build/verification-j8-j9-all-final.log`。旧仓HEAD仍为`2c6547a6`且工作区干净。

上一批程序桥水下走廊挂灯已改用传入配置，和玻璃顶板共享施工快照。两个正式入口反例证明旧读取会漏灯或多灯，修复后通过。内部程序桥入口删除两个无用参数，配置全限定依赖基线由10处收紧至9处。该批完整离线JUnit 2800项通过，0跳过、0中止、0失败，日志为`build/verification-j9-bridge-snapshot-final.log`。全语言1324份维护代码的千行检查通过，最大992有效行，日志为`build/verification-j9-source-sizes.log`。隔离服保持暂停。

本批把就绪路径缓存提取至同包`ReadinessPathCache`，保持两秒刷新及按世界会话清理，连接键使用两端不可变坐标和状态。新增回归覆盖刷新边界、端点方向与高程、连接状态、列表快照、加载异常重试及迟到结果隔离。反射表删除55项零消费别名，保留9个实际噪声字段，测试同步覆盖其映射与当前顺序读取方式。中文注释按现有准入、供给和指纹行为重写。完整离线JUnit 2798项通过，0跳过、0中止、0失败，日志为`build/verification-j9-readiness-reflection-final.log`。正式混淆客户端与实卡待R7，隔离服保持暂停。

J6细网格回退、J7跨度输入版本化与复用回归、失败/取消/中断回放，以及J9批次收集整理后，完整离线JUnit回归2790项通过，跳过、中止和失败均为零，日志为build/verification-j7-j9-regression.log。本轮未运行GameTest或隔离服。

J4合成山丘参数扫描显示坡权重0/1/4/16对应路线长度60.00/68.28/71.60/73.25格，累计爬升16/7/4/3格，峰值离散坡度1.500/0.500/0.500/0.500。固定坡权重1时水倍率1得到湿地距离24.49格，倍率1.25及以上选择零湿地路线，说明此夹具的切换阈值在1至1.25之间。数据来自合成地形，只验证参数对当前离散目标的响应，不代表真实地图调参结论。

最近一次打包的开发JAR位于fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar，大小为7791598字节，SHA-256为81DE27817CC925312921CFF3BE3A3DC2B32F560173E072809F1FCD403F917AD2，未安装到正式游戏或隔离服。其后J9源码拆分已编译并通过离线JUnit，尚未重新打包JAR。

## 剩余工作

J9下一项为F040。94个初始候选已核读44项，其中33项已整理、11项保留，另50项待核读。F025至F031已完成结构整理，F032和F036核读后保留独立证据字段与影子诊断入口，F033将128行路径定稿收敛为12行入口和单次运行阶段，F034把施工连续性扫描抽为独立同包检查器，F035把平行重叠候选筛选、路径接合与元数据组装分阶段处理。F036保留现有公开签名并修订影子说明。F037拆分指标测量，F039拆分模式DP，完整结果同输入对照通过。候选次序、共享预算、锁高、配置快照、回退、并发取消及施工检查语义由完整回归覆盖，具体逐文件状态见[逐文件整理清单](docs/J9-逐文件整理清单.md)。最终发布JAR继续单列收口。

完整离线JUnit 2930项通过，0跳过、0中止、0失败。Fabric GameTest源码编译通过，日志为`build/verification-j9-f036-f039-final.log`。维护性报告为808份生产Java、105789有效行、85个超8参非构造方法，生产双向包依赖29对。千行守卫覆盖的1317份源码全部通过。F037的2401组几何结果与F039的600组模式DP输入对照均与本批修改前源码一致，覆盖完整结果、输入未修改、普通失败和中断，见`build/verification-j9-f037-f039-parity.log`。本批生产有效行净增43行，用于阶段边界与单次求解状态。J9已核读44项，其中33项已整理、11项保留，另50项待核读，下一项F040。隔离服保持暂停。

J8已修正前级积存爬升额度、LEGACY末次长窗、投影额外峰谷及本批平台/预筛缺口。west五组与east四组非BASIC候选在列高模型中有效，七格窗口均为1/7。extreme五组保留原起点1273，真实求坡拒因为LOCKED_HEIGHT。BASIC继续按最新局部恢复见证处理。当前回放覆盖正式初稿、跨度协调与末尾全幅恢复，略过施工准备、结构定稿、自动改良、发布与区块施工，含水、正式建筑及真实施工继续按J8/R7执行。隔离服保持暂停。

J4的参数扫描仍只覆盖合成山丘和矩形水域，真实地形标定不能据此改默认值。J5的真实结构、长路施工及种子效果待R7。J6的按需细网格回退已完成离线代码闭环，生产窄口夹具验证8格无路、4格可通；格点相位、端点接边和真实世界效果仍待R7。J7跨度输入版本与按需复用已完成。版本覆盖路线站点与完整路幅、有效桥涵配置、维度海平面、采样缓存代际、地形场身份和河流会话状态，输入变化或会话降级时重提取。失败、取消和中断回放及复用回归通过离线套件。J8已完成16种子同地形同端点对照、新版坡权重扫描和新旧单种子原始路径导出，共同指标用于后验评分，并不代表两种搜索器采用同一目标函数。本批已补指定路宽/配置/障碍盒的正式施工体积回放，支持匹配地形CSV的持久道路NBT，保留定稿高程与跨度；并用相同测量类加载旧仓四种寻路与新版BAND，完成16种子、三轮重复的原始搜索耗时与调用线程分配量比较。冻结旧仓六拓扑的离线入口、来源与出厂参数已复核并完成48组点场、288条结果。本批另完成12组共享点位的两档主边限长对照。本批已补三组存档地形的原始寻路与体积投影。真实地形拓扑、含水及正式结构障碍样本、匹配定稿道路、实际挖填、精确同时峰值内存及同搜索目标的整路比较仍待继续。指标列`totalClimb`实际表示累计绝对高差。J9批次计数已提取，跨度复用上下文留在既有提取器，架构守卫通过且未增加包依赖。模板桥净空、灯距和支撑已贯穿片段配置，反射别名清理及保留映射回归已完成。长方法、其他注释语义及参照独立性继续按清单推进。隔离服继续暂停。T5的同种子新旧长路、正式混淆客户端、真实旧档、实卡和关联模组组合尚未执行。

J8/J9本批修正`RouteQualityMetrics`后验评价语义和`RuntimeLoadPolicy`预检通道说明。`TASKS.md`现列出16份冻结参照及2个候选原型，5个误指文档/工具提交的banner已改为代码来源。`FrozenBridgeSegment`和`FrozenHeightProfileService`归一类名及可见性后，分别与冻结旧仓同名类正文92行和116行一致，依赖实现不包含在类正文对照内。`FrozenBridgePairIndex`已追溯到提交`8124a9344a71b2292bc1eb22e5c4cd63b040bfe2`的生产`BridgePairIndex`，不作为旧仓兼容依据。新增核对确认`FrozenConstructionSpanMasks`的73行掩码方法及`xzKey`与提交`9fa7b6e1b54f9d6a984ad185f0a55aa2edb01563`的`PathFeature`内联实现一致；`FrozenLegacyTargetProfile`的`apply`方法与`44d35834988bc779169ef62c7b6131fede926bf7`一致；`FrozenBridgeShareService`及`Round43WidthRasterReference`分别与`624110f`、`33e95836`的生产类归一后代码一致，后者共用`SplineHelper`几何辅助。`Road.SpanRange`已移入`RoadSpanProfileOps`，消除纵断面算法对`Road`编排器的类型依赖。随后清理`Road.tryGenerateRoadCandidate`内23行未再读取的状态回写并移除未读取的`featureConfig`字段，再将自动路线改良和复验抽取为`improveAutomaticRoute`。全量离线回归2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-road-quality-stage.log`。其它参照来源逐段对应和J9结构清理仍在推进。

本批将`FrozenRoadChunkPlanCompiler`对生产`RoadPhysicalReuseNormalizer`的五处调用改为独立冻结实现，涵洞施工切片已有定向回归覆盖。`FrozenConstructionTransaction`与`4abfd3e0`生产事务正文对应，`FrozenReadinessCoverageStore`与`2b4d06e`生产类对应；区块计划编译器与物理复用归一器以`3e2af6a`为基线，并记录后续涵洞规则提交。完整离线JUnit回归2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-frozen-compiler-isolation.log`。提交`de016afa`已推送并确认`HEAD`与`origin/main`一致。隔离服继续暂停，J9其余Frozen/Reference来源核对继续推进。
本轮继续核对冻结参照边界。`FrozenDirectionalCandidate`已改正来源为`e680bfb5`，并验证其归一类名后的正文与提交完全一致。`DenseFmmReference`曾是`af5cc72`轴向FMM的稠密对照，后在`d4c8b084`与生产算法一同更新为八邻接边代价传播，当前用途是存储/工作集一致性，不代表旧FMM或旧仓基线。`LegacyCurveRasterReference`来源为`2a6fc2d3`的三个后处理方法；`FrozenConstructionStationWork`来自`PathFeature@3e2af6a`，运行版已换接当前施工访问端口，比较站点事件而不覆盖下游构件。`chunk-transaction-5b399d5.java.txt`仍由AST测试读取，当前分支没有站点循环文本快照。
随后将`Road.tryGenerateRoadCandidate`的初始剖面恢复及保护/复用跨度补入阶段抽为`prepareInitialRoadProfile`，主方法约从272行减到231行。`RoadUnitStationsTest`改为验证单位站补齐先于新阶段，并继续检查铺面模式与恢复入口。使用本机JDK 21运行`:common:roadJUnitRegressionSuite --offline`，2791项通过，0跳过、0中止、0失败；维护报告为800份生产Java、104710有效行、143个超过8参数方法、0份超过800行。未运行GameTest或隔离服。

本批再将跨度回写后的施工修高、路口合并复验、计划一致性、末次修高和涉水收尾抽为`prepareRoadForStructureFinalization`，与此前的自动改良、初始剖面准备一起缩短`tryGenerateRoadCandidate`。`RoadUnitStationsTest`新增AST顺序守卫，覆盖求坡准备、跨度回写、施工涉水阶段和结构定稿，并核对施工修复至涉水验收的内部顺序及求坡模式快照传递。主方法156物理行，新阶段84物理行，均从方法声明计至结束括号。JDK 21下完整离线JUnit 2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-road-finalization-stage.log`。维护报告为800份生产Java、104722有效行、143个超过8参数方法、0份超过800行，生产有效代码较上批104710行增加12行。未运行GameTest或隔离服。
用户要求本批代码验证后使用本机凭证同步GitHub。2026-12-10已推送累积提交`d4c8b084`、同步记录`472031b0`、J9粗路径几何拆分`98fdf737`、同步基线`19d4cf9d`及参照整理`8d54d8a3`、`63daf520`。2026-12-11又推送`Road`候选状态清理`7d60d977`、未读取的`featureConfig`字段清理`c842a068`、自动路线质量阶段抽取`8cf15f12`和冻结编译器独立性修复`de016afa`，远端`main`已核对一致。

J9前一批将`FrozenProfileDpSolver`的重复职责注释合并，并核准其参照来源为中间提交`326742d7880660cd829914a68307cd60a16682a8`中的`ProfileDpSolver`。算法正文未改。该批离线JUnit回归2790项通过，0跳过、0中止、0失败，日志为`build/verification-j7-j9-regression-final.log`。

随后把`CoarseHeightAwarePlanner`中的平面路段相交与路幅距离计算拆到`CoarseRouteGeometry`，用`Segment`替换9参数距离查询，保留原判定并补充交叉、共端点及路幅边界测试。完整离线JUnit 2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-coarse-route-geometry.log`。维护报告为800份生产Java、104720有效行、143个超过8参数的非构造方法、0份超过800行。隔离服未启动。

本轮继续校正A4/A5已删除旧寻路器的引用，并清除A7占位符和A8历史TODO。`FinslerMetric`说明现与八邻接离散传播及硬禁行查询一致，不再声称连续测地线精确求解；权重说明明确坡度项对上/下坡对称计罚，障碍倍率不会扩张硬净空。快照作用域判定及日志口径未改。

`ObstacleField`及`ObstaclePotential`说明也已对齐实现。软势为零只表示不增加代价，硬禁行由独立判定提供；欧氏距离精确性只针对离散掩码，不代替真实障碍采样完整性。

模板桥批次维护性报告覆盖803份生产Java及104640有效行，123个超过8参数的非构造方法，0份生产Java超过800有效行。相对该批起点`17f1224d`增加15有效行、减少2个超8参数方法。模板桥通过本站请求和投影对象收拢内部输入，世界适配器按职责移出主类。程序桥内部施工和铺装请求整理见上一批记录。生产双向依赖29对，重复导入计数已逐项更新且守卫通过。该批全语言1337份维护代码均不超过1000有效行，最大992行。其余编排、包关系和注释语义继续按J9推进。

J8新增`sharedRouteObjectiveReplay`，可读取新旧原始路径导出并按同一地形坡度边代价后验计分。评分未纳入结构、路幅或施工约束，搜索器的实际目标函数仍未对齐。

种子0、坡权重1的同模型评分为旧PF 2277.225、新BAND 1351.253；路线分别469站和234站。分数仅用于评价既有中心线，不能代替整幅净空、修高、施工量或性能对照。对应日志为`build/verification-j8-shared-objective-legacy-seed0.log`及`build/verification-j8-shared-objective-band-seed0.log`。

默认LEGACY已恢复粗地形分类、AUTO倾向与地下穿行恢复，裁切后的单站涵洞转为合法短跨。已补重复三维站冲突、硬高差原因及部分施工高度复核，并修复两个保护缺口间单站插值除零。末次修高现由世界入口批量精采实际地形，沿用施工挖深32格、填高8格的硬界限。纯几何入口限制在原高程范围，物理入口传入世界与缓存。主要生成出口重新套用手绘意图并检查可施工性，结构绕行失败时恢复原稿及匹配的走廊快照后重判。

隧道判据已改读实际累计XZ距离及本轮软坡限，覆盖轴向一格、对角、稀疏八格及不对称引道。局部干地与含水搜索共用总状态和墙钟额度，干地子额度耗尽后继续含水候选。移除1.6/2.6倍的前置长度剪枝，搜索与接纳共用长度换算，搜索上限覆盖现有各接纳入口，普通路、建筑及水域各自的最终长度限制继续由相应入口执行。平地绕墙反例已先红后绿。

取消沿快照解析和采样任务传播。GPU 资格校验只接受真实 GPU 批次，CPU 降级保持后续校验资格。损坏 UTF-8 与缺失 schema 隔离，普通 IO 故障继续可重试。端点注册归服务端线程，即时 API 生成使用既有生成池与受控等待，异常只清理本次遗留的生成状态。自动保存失败遵守重试间隔，路线写队列在退出和换档边界排空。

D-15 与 D-25 的旧解释已更正。本路路口失配计入未匹配数，已成功结果优先于失败记录，局修只有被接纳才覆盖原结果。报告关于 BuildFrame 世界引用、allOf 提前返回、当前指纹变化 NPE 及菜单重复的判断仍按实际调用记录处理。LEGACY_DIRECT 跨越协商有真实消费者，继续保留。柔性坡限开关继续服从可通行硬边界。

删除零调用RuntimeBridgeRegistry及其不可达子链中的CulvertJudge、孤儿地图瓦片链和无消费字段，收敛部分多层转发。RoadDependencyReplanner负责失效支路重排，RoutePathPointIndex负责手绘最近点索引。compat与runtime直接双向依赖已解除。原守卫口径26对，审计AST数据按根包归一并纳入全限定名后生产29对、含测试及benchmark为44对。147个超八参数方法不含构造器，计入构造器为162个，属于联合审查时的统计。本轮已修守卫根包类型、成员及静态导入归属，并更新真实基线。移除旧剪枝属性后planning到core的导入由80降至79，生产双向依赖仍为29对。职责拆分与长参数继续按J9整理。

此前已修正部分中文注释硬伤和历史描述。1273份维护Java说明注释的历史语言扫描无英文命中，包含28份benchmark，最后79份历史标签整理经JDK词法器确认业务令牌相同。两份算法报告又分别列出21处及A1至A24的语义疑点。本批修订14份文件的单位、职责、模式近似和复杂度说明，JDK词法器确认业务令牌相同。已更正采样算术、逐站/隔站坡限、坡度百分比及FMM实际轴向模型，剩余语义疑点继续逐项核读。

## 既往批次验证与产物

当前联合修复批次的2770项离线JUnit回归及7项Fabric测试全部通过，跳过、中止及失败均为零。Fabric构建、独立API验包和3项反向验包通过。证据为build/verification-j3-grade-complete4.log。J3长坡新增的长坡窗口、真实水平距离、桥跨切分、DP与回落一致性、端点接坡及失败快照兼容回归已纳入本批。首批2757项通过记录为build/verification-joint-audit-batch1-complete.log，第二批2763项记录为build/verification-joint-audit-batch2-complete.log。J1跨度反例与J6平地绕墙反例均记录先红后绿，14份纯注释修订经JDK词法器确认业务令牌相同。

此前批次的2755项离线回归、102项本地GameTest及7项Fabric测试通过，跳过、中止与失败均为零。Fabric构建、独立API验包及三项反向验包通过，日志为build/verification-third-audit-delivery-complete.log，最后成品构建记录为build/verification-third-audit-final-artifact.log。这些历史套件尚未覆盖联合审查的新反例。

联合分析阶段复跑AlgorithmDynamicProbes、FmmPathShapeProbe及BandSmoothingProbe，日志为build/verification-joint-audit-ag-probes.log和build/verification-joint-audit-geometry-probes.log。方向退化、回溯偏折及三项跨度残余得到确认，随后已实施本批跨度等修复。FMM方向代价、平地长波偏折与默认完整路幅生成仍未修复。

两报告的判断按实际消费者裁定。REPRO-5传入派生Future，不能据此认定已修复的生产取消链仍有问题。FMM已有checkpoint到throttleSearch的让渡链。EXP-4同时改变代价权重与搜索策略，仍需同目标函数比较。旧纯函数输出一致仅覆盖探针调用范围，原始0.9.312失败快照缺失，历史占地重放与当前完整生成链分别记录。

此前批次 GameTest 首轮出现三项旧水位断言、一项旧观景范围夹具及一项桥头削平选项遗漏。修正后全部 102 项重跑通过，覆盖水体分层、真实铺装、观景拒建结算及削平与保护选项的独立行为。

26 项 Python 测试、25 份独立 API 源码与 82 份资源契约通过。18 份 Frozen/Reference 参照均注明其新版中间提交来源，真正旧版整路与存档行为仍待 T5 核对。

此前批次相对 e0ed5873 的统计见 build/third-audit-metrics/final-summary.json。本批当前生产Java为797份、104212有效行，最大767行；1314份维护代码最大970行，全部符合千行上限，证据为build/verification-j3-grade-sizes.log。已移除旧陡坡剪枝专用测试，长度测试改走实际接纳入口，并加入真实局部搜索绕墙反例和长坡窗口独立对拍。

当前开发产物位于 fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar，大小为7788020字节，SHA-256为1E70D1517E485C576465C07C558E5BAAC25C459E22DBDD15D1B4E8B0362B3869。对应当前工作区的J3长坡窗口批次，尚未安装到正式游戏或隔离服。

## 既往待验证范围记录

隔离服继续保持用户指定的暂停状态。本批已实施代码修改并执行离线回归，未运行GameTest或服务器。J3的DP长坡与水工口径已完成离线代码验证，整路效果仍待R7。J4、J5的传播和路幅校验代码已落地，真实地形与施工结果仍待R7。J6细网格及剪枝代码闭环通过生产端离线测试，格点相位、端点接边与真实世界效果仍待R7。J7跨度输入版本、按需复用及失败/取消回放已通过离线验证。J8已补正式施工体积回放及原始寻路同入口耗时、调用线程分配量测量，匹配定稿道路、实际挖填、共享搜索目标和全线程峰值内存仍待继续。T5的同种子新旧长路、正式混淆客户端、真实旧档、实卡与关联模组组合尚未执行。包依赖、长参数入口及其余注释语义继续按J9处理。

冻结旧仓保持干净。下文历史构建摘要对应各自批次的产物，当前开发 JAR 以本文记录为准。

## 较早批次记录

以下保存各批实现与当时验证结果，当前状态以本文开头及TASKS开头为准。

当前以Antigravity报告基线e23a1f4c推进T1至T5。T1至T3已记录批次完成，T4最新完成精确采样文件缓存与线程池预算清理。2720项离线回归、102项本地GameTest、7项Fabric测试及构建通过，日志build/verification-t4w-complete.log。生产Java有效代码105943行，相对审查基线净减4729行。1303份维护代码均不超过1000有效行，最大979行。真实整路、客户端、旧档与完整性能仍归T5，隔离服暂停。

ThreadPoolManager清理五处Throwable兜底，局修首次建池的致命预算错误向提交方传播，两个实际提交反例在修改前失败。普通可选提供方故障仍由API边界隔离，两个正例实际完成任务。删除四个私有转发或恒定容量方法，修正角色视图、物理池和地图线程中文契约。135项定向及完整验证通过，生产有效代码净减31行。

FileBackedAccurateSampleStore由624至341有效行，瓦片覆盖和正文归SparseAccurateTile，格式校验与压缩归SparseAccurateTileCodec。五个实际操作阶段、31份文件字节摘要一致，新旧实现交叉读取通过。10项文件与关闭并发检查、88项采样链检查及最终完整验证通过，本批生产有效代码净减3行。线程池配置兜底、私有转发与历史说明已完成本批整理，两批合计净减34行。全仓中文注释语义仍按实际调用链逐文件复核；J9本批已修正RuntimeLoadPolicy预检通道注释，其他文件继续按清单核查。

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

隔离服由用户暂停，联合审查新增修复按TASKS的J1至J9推进。既有目录为D:\云游四海-Mod源码\_audit\roadweaver-harness-retest\_fresh_route_09284\server，历史端口25589。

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

common:test 依赖 roadJUnitRegressionSuite，会执行完整离线套件。单独验证可直接调用 roadJUnitRegressionSuite，结合实际测试计数、退出码、GameTest XML 与构建结果核对。

## 历史索引

- [截至0.9.319的完整交接](docs/archive/HANDOFF-2026-12-07.md)保存历版根因、坐标、回传及证据摘要。
- [截至0.9.319的原任务记录](docs/archive/TASKS-2026-12-07.md)保存原任务表及未决实机范围。

历史版本判断与活动任务按当时上下文解释，当前任务状态以TASKS为准。
