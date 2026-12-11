# 道路模组整体任务清单

更新于北京时间2026年12月11日。目标是生成平缓、连续、能实际通行的道路，同时减少重复逻辑、理清职责并修正注释。

## 当前交付状态

第三份报告以新版 e0ed5873 与冻结旧版 2c6547a6 为审查基线，此前修复及离线验证记录保留。2026年12月10日综合两份独立算法报告并复查当前源码后，确认跨度、末次修高、方向代价、回溯和完整路幅处理仍有缺口。此前“确认问题均已修复”的概括过早，当前剩余事项以本文联合审查任务为准。D-15 的失配锚点豁免和 D-25 的候补覆盖解释已更正，原先的反驳不成立。

联合复核基线为 e0ed58734df3120db3f346fef72d83f8ada6eca6，既往修复已分批提交并同步GitHub。本批从9b513e9e继续完成J9的F010至F015，完整离线2842项通过，本批源码随批次提交同步GitHub。J9共处理15项、判保留7项、待核读72项，下一项F016。J8的三组15条严格端点回放已完成，west长坡的两处原因已定位并列为待修，extreme五组仍因高度阶跃拒绝，平缓目标尚未收口。J3至J7已有离线代码验证，真实整路效果继续归R7，隔离服保持暂停。

报告原件位于 C:/Users/18364/.gemini/antigravity/brain/43f37889-c9f6-4540-8a2b-b0fab320e216/roadweaver-next-e0ed5873-vs-legacy-audit-report.md。

| 批次 | 本轮结果 | 当前边界 |
| --- | --- | --- |
| Batch 1 | 已落地默认粗地形、地下穿行及生命周期修复 | 本轮已修跨度重叠和末次修高地形来源，整路实机仍归R7 |
| Batch 2 | 已落地边级绕障、路幅查询、水深洞壳、借道及手绘相关修改 | J3水工净空和J5默认全幅终验已有离线代码闭环，真实整路效果仍归R7 |
| Batch 3 | 修正取消、GPU 校验资格、损坏隔离、API 调度、配置、反射及装饰体积 | 离线验证通过，真实 GPU 与整包组合归 T5 |
| Batch 4 | 删除死类和孤儿瓦片链，收敛内部重载，修正部分守卫及冻结参照来源 | 守卫已统一根包类型与成员归属，当前生产双向依赖29对，职责解环继续按J9处理 |
| Batch 5 | 已修正部分注释硬伤，清理部分历史标签、悬空文档及旧职责说明，语言扫描补齐benchmark | 全量语言扫描通过，两份算法报告又列出语义矛盾，继续按J9逐项核读 |
| T5 | 同种子新旧整路、正式混淆客户端、旧档、实卡及关联模组运行 | 隔离服继续暂停，本轮未执行 |

## 第三份报告逐项处理结果

| 条目 | 实际处理与取舍 |
| --- | --- |
| F-01 | 移除默认 LEGACY 绕过粗地形分类的早退，恢复 AUTO 倾向、三维重搜与村口亏损评估。纵断面求解模式继续由原开关选择。 |
| F-02 | 各模式都可去桥试算，按最终高程保留相关跨越，补齐 ROAD_CROSSING 与 CULVERT。 |
| F-03 | 裁切后仅余一站的涵洞转为合法短涉水跨度，避免输出必被终验拒收的单站 CULVERT。 |
| F-04 | reconcile已保留涵洞与海底隧道，未加载水域的低位桥也检查水位条件。已修同区间CULVERT与BRIDGE重叠，裁切后合法短跨继续保留，新增输入顺序与规范化幂等回归，归J1。 |
| F-05 | 已识别两种高差原因，捕获重复三维站冲突并补施工高度检查，修复两个缺口间单站线性回退除零。本轮末次修高改为实际地形精采，普通路沿用施工挖填界限，主生成与开局出口传入世界和缓存，末次修复后重新套用手绘意图并复核可施工性，归J2。 |
| F-06 | 模板桥着陆传递真实拒建站和原因，空拒建累加器不再把无原因失败永久结案。 |
| F-07 | 非空路径也服从短 TTL，暂停供给时复位并发缓存，返回主世界可重新下发线程数。 |
| F-08 | 关闭道路生成时运行期任务返回失败，API 保留待规划状态，不再凭空写 COMPLETED。 |
| F-09 | 障碍作用于真实边，覆盖对角和边内采样，搜索外扩随弦长在 128 至 1024 格间调整。 |
| F-10 | 建筑索引已覆盖最大查询净空，修坡、修水与地表恢复传入规划路幅。最终接纳日志已改传collisionClearance。LEGACY与DP共享最终全幅施工验收和恢复入口，真实整路效果归R7。 |
| F-11 | 本路失配路口计入未匹配数，借道、路口与沿路内容的跨度消费者补齐 CULVERT。 |
| F-12 | 水面统一取首个空气格，河床取首个水格，深度按同列之差计算。已加载桥服从 bridgeDeckClearance。 |
| F-13 | 已按完整洞壳与顶板偏移修正水下覆土和洞口净空。本批已将片段配置快照贯穿隧道预检、断面角色、灯位、洞壳避让、观景拱壳与封水落块，计划持有不可变施工参数。洞内路口补查实际开挖的顶层，跨度灯位缓存改用与施工相同的全路站序。地面、水面、河床、短跨与涵洞净空均有离线回归，整路实测归R7。 |
| F-14 | CPU 降级不能完成 GPU 资格校验，CPU 中断抛取消，创建与校验边界继续传播取消和致命错误。 |
| F-15 | 快照组合任务保留起点解析Future，取消沿实际上游传播。联合复核维持生产调用点已修结论。REPRO-5把upstream.thenAccept的派生Future传给compose，只证明派生Future不会反向取消其父任务，不能据此要求compose取消未传入的父任务。 |
| F-16 | 自动保存成功与失败都更新时间戳，失败重试遵守间隔。 |
| F-17 | 五类文本存储对无效 UTF-8 进入内容损坏隔离，账本缺失 schema 也隔离。普通读取失败保留重试，旧 schema 按已有版本契约处理。 |
| F-18 | 端点注册投递服务端并去重，即时生成交给既有生成池，主线程受控等待处理回投任务，finally 只复位本次遗留状态。 |
| F-19 | 删除主路会撤销台账、失效依赖并重开重规划。降高事务检查所有已有支路与替代支撑，跨路型复用及多层接点共用实际几何判据。 |
| F-20 | 手绘路径已免自动裁头，提交携带不可变原路径，固定锚点参与求解，局部回退恢复相交跨度。本轮保留规范化与旧路加载中的合法单站TUNNEL，末次改高出口重新套用手绘意图并复核施工高度，归J1、J2。 |
| F-21 | 已成功或入库结果优先于失败记录，局修只有胜出才替换既有成功结果，避免冗余补边与重复计数。 |
| F-22 | 粗精复用已按XZ和采样步长对应的垂直容差匹配，合并候选拒绝改变XZ。本轮通过统一fixedGradeAt覆盖隧道、借道、固定锚点与保护缺口，路口接坡和借道降高同时保护这些角色，EXP-5a进入正式回归，归J1。 |
| F-23 | 粗搜索、桥掩码和手绘采地高继续传播取消及致命错误，批量采样结果直接复用，海平面读取当前世界。 |
| F-24 | 补齐宽度、涵洞、步距与聚簇配置范围。旧坡罚键由现有解码忽略并取当前 30/300 默认值，保留当前配置语义。 |
| F-25 | 桥头额外削平已使用bumpCutEnabled，保护块开关不再控制自然凸起清理。坡限开关与可通行硬高差已有区分，但配置文案仍承诺关闭后直接硬爬，LEGACY的GradeCap窗口也未进入DP约束，语义统一尚未完成，归J3、J9。 |
| F-26 | 瓦片状态及在途表绑定捕获的代际对象，旧请求不能写入新代缓存。Streams 归零复位目标，SYSTEM_PRESSURE 接入真实辅助暂停来源。 |
| F-27 | BlendedNoise 八个字段补齐实际 Fabric 映射别名，独立 API 契约按真实返回类型验证。 |
| F-28 | 起点归属使用真实跨块位置，沿用已配置的生成端点范围。丢弃草稿同时撤销供体复用数据，反向与已完成主路按实际身份处理。 |
| F-29 | 道路接纳后才标记准备走廊，结构恢复按实际候选刷新准备状态，多建筑回退保留首轮已接纳修复。 |
| F-30 | 路牌、灯柱与附属底座按完整体积检查保护、流体及区块边界，渡口牌移出路面。中途 Deferred 也发布本次已完成的预览变化。 |
| F-31 | CulvertJudge曾被RoadConstructionSafety死子链引用，但整条上游链生产不可达，已连同专用孤立测试删除。其六格上限未作为现行施工规则补回。合并次路的原始几何仍进入后续并排检查。 |
| F-32 | 求解热循环接回已有线程占空让渡入口。LEGACY_DIRECT 的跨越协商有真实消费者，继续保留，完整路径规划修正模式早退。 |
| F-33 | 修正建世界空设置、注册表可见性、Diorama 补丁版本、路线写队列排空、负偏移取整、最近点索引、批采复用、重复采地高与 nanoTime 回绕。稀疏走廊与加密施工中心分别受限修复，两个阶段继续使用各自几何。 |

## 第二份审查逐项处理结果

| 条目 | 实际处理与复核结论 |
| --- | --- |
| D-01 | 按实际接纳的借道结果跳过并排改线，撤销的原路继续检查，删除引用相等判定。 |
| D-02 | FinalRoadHeightRepair固定首尾及跨度高程，在普通路段接坡，删除4096轮全局平滑及按台阶补缺口的兜底。 |
| D-03 | 水下隧道按完整路幅及实际顶板偏移判定，顶板必须低于最低水格，跨度处理与水域终验共用判据。 |
| D-04 | NBT与施工账本区分文件读取失败和内存解析损坏，损坏内容隔离，隔离失败保留原件及只读状态，读取失败仍可重试。 |
| D-05 | 闲时入口遵守停服、暂停和道路开关，提交失败结束当前提交循环。 |
| D-06 | 注入结算的UncheckedIOException保留待办重试，成功标记后才结算丢弃数，取消与致命错误继续传播。 |
| D-07 | 接纳XZ改线时刷新相应走廊快照，拒绝候选后恢复原走廊，河流自动绕行遵守automatic标记。 |
| D-08 | 删除保护体素阻断后误入的浅封顶分支，施工不再越过计划顶板写到山表。 |
| D-09 | 客户端注册类型化RegistryAccess供应方，删除Minecraft类与成员名字符串反射。 |
| D-10 | 开局预算与游玩期两线程限制正确切换，进入开局更新自适应线程预算，离开受限阶段释放限制。 |
| D-11 | 四处快照激活使用真实附加路幅，删除把局修搜索半径当附加路幅的传参。 |
| D-12 | 运行期提交前复核实际主次路支撑，匹配排除主路缺口与借道段，裁头同时检查高差。 |
| D-13 | 中心去重返回旧站到新站映射，借道、共用范围、锚点及端点走廊同步重绑。 |
| D-14 | 涵洞扩段使用当前候选高程，隧道与涵洞冲突统一处理，恢复保留TUNNEL_JUNCTION元数据，合并掩码共用ConstructionSpanMasks。crossObserved仍允许抬高旧桥接岸，TUNNEL_JUNCTION仍可随草稿迁移。 |
| D-15 | 已更正此前豁免解释，本路失配 JUNCTION_ANCHOR 与 TUNNEL_JUNCTION 均计入未匹配数，外部路口仍由独立字段携带。 |
| D-16 | 质量改线及完整占地修复后再确定隧道角色，道路和连接正式接纳后准备沿路内容及标记走廊。候选淘汰保持原有撤销语义。 |
| D-17 | 只有实际执行且校验成功的GPU批次记录OPENCL，CPU对照采样不再计入生产样本数。 |
| D-18 | 补齐服务端及维度卸载清理、手绘优先计时、分片地图修订与施工帧缓存。BuildFrame本身没有世界引用，报告的世界泄漏定性不成立。 |
| D-19 | 共用主干限制前向匹配，连接线Y线性插值，DP固定完整共享接近剖面。 |
| D-20 | 粗瓦片任务保留原TaskRole，清缓存使旧代次失效，关池取消排队Future并唤醒完成队列。OpenCL维护关闭保留中断标志并逐会话释放。 |
| D-21 | 批次失败仍清理各准备任务与票据，普通路基最低施工层和桥墩水道体积与落块一致，模板BLOCKED在不持有桥面时仍拒建。allOf提前返回的报告解释不成立。 |
| D-22 | 对应异常边界传播取消与致命错误，规划快照自有子任务联动取消，过期纪元抛取消。共享任务使用独立等待视图，河流预热使用受控执行器。 |
| D-23 | 局修执行器获取后排空退役池，四处调容入口遵守停服状态。 |
| D-24 | 收集既有村庄和出生点，扩域重算直接废弃对应路径键，供给线程缓存暂停时复位，已规划路径就绪缓存使用短TTL。 |
| D-25 | 已更正此前 remaining 解释，实际成功结果优先于失败记录，局修只在被接纳时替换原结果。开局终验继续使用配置快照，先入库再准备沿路内容。 |
| D-26 | API连接表写回在服务端线程执行，保留已完成和生成中连接，迟到结果不能复活已删边，自动接线遵守跨距与屏蔽。手工连接继续使用三维身份契约。 |
| D-27 | 开局检查点读取失败带退避重读，未知状态不误跑开局。跨度追加不改变当前指纹，报告的未来指纹变化NPE未按现存缺陷处理。 |
| D-28 | 只有带明确拒建站及原因的结果才进入拒建缺口和废弃结算，无原因失败保留恢复资格。 |
| D-29 | 精采按块返回本次局部结果，避免再次查共享LRU丢列。密度图反射增加当前Fabric Intermediary别名并删除Forge SRG表。 |
| D-30 | 保护缺口接坡固定首尾、借道及锚点，旧档无所有者主路按实际几何匹配改高前版本。 |
| D-31 | 地图读客户端会话快照，施工确认统计在服务端执行后回到客户端，路线写盘进入串行后台队列。修订号与世界会话隔离保存回调，退出前最新编辑仍可排队。多人手绘继续遵守现有支持范围。 |
| D-32 | 修正水域和改线坐标日志、minimumTerrain、AB约束与计数器、运行期桥掩码、换档计数、圆外终点、采样遥测、文件解压上限与编码失败缓存、带状搜索中断。 |

## 死代码、代码结构与注释整理

| 条目 | 处理结果 |
| --- | --- |
| DEL-01 | 删除废弃同步规划、零调用截断器及专用孤立测试，保留异步规划和实际端点消费者。 |
| DEL-02 | 已删除 RoadConstructionSafety 的无调用逻辑，并撤销上一轮拆出的零调用 RuntimeBridgeRegistry。 |
| DEL-03 | 删除恒空supplementalConnection和零调用几何连通方法，保留真实主连接发布。 |
| DEL-04 | 删除未调用私有无参等待入口及重复分支，SYSTEM_PRESSURE有实际生产来源，继续保留。 |
| DEL-05 | 删除步距三仅扩宽度后仍必拒的补丁和跨度计数恒假分支。 |
| DEL-06 | 清理GPU、就绪、地图和编辑器死字段与方法，桥分段删除无效高程传参，模式观测删除未消费坡限参数。 |
| DEL-07 | 配置守卫改用生产AST调用，删除死测试辅助、损坏探针、无消费者构建属性及模板模组依赖，同步资源契约。 |

- postprocess生产与测试整体归入pathlogic.postprocess。进度与遥测归runtime.progress，采样器通过SamplingTelemetry报告，不再直接写开局阶段。14处核心包补充中文职责、状态、坐标和失败边界。
- SegmentPaver八层铺装重载收敛为PaveRequest。TargetProfileRepair使用Options，TargetProfileSolver使用Request。实际调用、GameTest与入口接线守卫同步修改。
- 地图施工确认归已有RouteBuildConfirmScreen，客户端统计遵守世界、当前界面和路线快照身份，未加载区块按实际状态说明。
- ThreadPoolManager继续统一持有物理池、角色与纪元。LocalRouteSearch已有Window、Constraints和前沿容器，BridgeBuilder已有分段规划及写入组件，本轮未继续新增只传参的包装层。仍存在低于千行的较长方法与长参数入口，后续变化依据实际职责拆分。
- 默认LEGACY、显式DP及AB均有真实消费者，继续保留。两个配置菜单已共用OpenScreenEntry，未重复实现报告提出的合并方案。独立公开API按兼容保留。
- 清理悬空和重复文档、过时历史叙述、无效@param说明及未使用导入。补齐手绘会话、文件写队列、共享锁高、涉水节点、精采求坡和桥隧角色的当前中文契约。
- 中文说明注释的扫描范围与实际语义覆盖见本文“本轮验证与统计”。脚本和内核保留必要机器标记，第三方 Gradle 包装器原说明保留。

## 此前批次验证与统计

- 最终完整验证通过 2755 项离线回归、102 项本地 GameTest 与 7 项 Fabric 测试，跳过、中止和失败均为零。Fabric 构建、独立 API 验包及三项反向验包通过，日志为 build/verification-third-audit-delivery-complete.log。最后空注释空格整理后的成品构建记录为 build/verification-third-audit-final-artifact.log。
- 两组 Python 检查共 26 项通过，25 份独立 API 源码与 82 份资源契约通过。证据为 build/verification-third-audit-python-parity.log、build/verification-third-audit-python-evidence.log 与 build/verification-third-audit-contract.log。该契约检查覆盖接口及资源保留范围。
- 相对 e0ed5873，生产 Java 从 810 份、105406 有效行变为 796 份、104136 有效行，净减 1270 行。纯注释从 16529 行降至 15550 行，净减 979 行。生产文件最大 767 有效行，全部 1312 份维护代码最大 970 行，证据为 build/third-audit-metrics/final-summary.json 与 build/verification-third-audit-final-sizes.log。
- 全部 1273 份维护 Java 的说明注释语言扫描无英文命中，包含 28 份 benchmark。历史标签整理使用真实注释词法范围，最后 79 份文件的业务令牌完全一致，证据为 build/verification-third-audit-comment-token-parity.log。另行人工修正悬空常量说明、过时职责和余弦阈值方向。
- 维护性报告使用真实语法树和 Javadoc 附着关系，覆盖 common 与 Fabric 全部生产 Java。来源缺失与跳过改为失败，主套件同时检查测试及容器的跳过、中止。18 份 Frozen/Reference 参照明确来自新版重构中间提交。
- 主链反例进入正式套件，新增单站接坡除零反例已先红后绿。GameTest 首轮发现三项旧水位断言、一项旧观景范围夹具和一项桥头削平配置遗漏，修正后重新通过全部 102 项。其余修复按对应实际入口及完整回归验证，各反例是否先红后绿按各自日志记录。

以上2755项回归和102项GameTest属于此前批次。联合复核阶段只复跑AlgorithmDynamicProbes、FmmPathShapeProbe及BandSmoothingProbe，日志为build/verification-joint-audit-ag-probes.log与build/verification-joint-audit-geometry-probes.log。随后代码修复及当前验证见下节。本轮未启动隔离服。

## 联合审查首批代码执行记录

- J1已修物理角色锁高、涵洞与桥重叠、裁切短跨、合法单站隧道及旧路加载。路口接坡固定既有物理跨度和对端，借道降高保护已固定站。跨度反例先红日志为build/verification-j1-red.log，针对性59项回归见build/verification-j1-focused.log。
- J2末次修高接实际地形精采，限制普通路挖填，主要出口复核手绘意图和实际可施工高度。结构绕行失败恢复原稿及匹配快照后重判。世界入口显式传入世界和缓存，纯几何入口只按既有高程范围修复几何。
- J3隧道爬坡与开洞比较使用实际累计XZ距离及本轮软坡限，覆盖轴向、对角、稀疏输入、不对称引道和配置坡限。与末次修高相关的38项回归见build/verification-j3-spacing-focused.log。当时DP长坡、水体净空和施工配置快照仍在待办，施工部分的后续修复见第二批记录。
- J6陆路子额度耗尽后继续含水搜索，两个阶段共用总状态和墙钟额度。搜索长度剪枝覆盖各接纳入口允许的范围，通用、建筑、水域接纳共用长度换算。移除1.6/2.6陡坡分类及其调试属性，删除9项只固定旧剪枝策略的测试，将长度测试改为实际接纳入口并补平地绕墙的真实搜索反例。该反例先红后绿，39项针对性回归见build/verification-j6-length-red.log与build/verification-j6-length-green.log。
- J9结构守卫统一根包类型和成员归属，生产实际双向依赖为29对。修正StructureRepair净空日志参数，14份文件的纯注释修订覆盖搜索步长、模式一阶近似、隔站约束、坡度单位、采样算术、复杂度及实际职责。业务令牌一致见build/verification-joint-audit-batch1-comments.log。
- 首批全量离线回归2757项及7项Fabric测试通过，跳过、中止及失败均为零。Fabric构建、独立API验包及3项反向验包通过，日志为build/verification-joint-audit-batch1-complete.log。此前2755项、首轮2765项及当前2757项各对应不同源码，数量变化包括上述旧策略测试移除与实际行为回归新增。
- 首批1311份维护代码全部低于1000有效行，最大970行。生产Java为796份、104126有效行，最大767行，证据为build/source-size-audit/results.json及build/verification-joint-audit-batch1-sizes.log。git diff --check通过。本批未运行GameTest，隔离服继续暂停。

## 联合审查第二批代码执行记录

- J3施工入口按区块取得配置副本，并向单站适配器传递TunnelBuildSettings。隧道预检与TunnelPlan共用该不可变参数，洞口、洞内路口、覆土角色、灯位、侧墙、观景拱壳、封水和洞体避让沿用同一份尺寸。已有公开入口保留，按调用开始时的配置构造计划。
- 单站隧道预检改用SegmentRequest传递同轮输入，内部预检入口由11个参数收敛为5个参数。BuildFrame新增接收不可变桥范围参数的入口，避免洞体缓存为了计算桥范围重新读取全局配置。
- 补齐两处实际缺陷。洞内路口预检少查了施工会挖掉的顶层，现按完整开挖高度检查流体与保护。灯位缓存原先从隧道跨度起点重算间隔，现与实际挂灯统一使用全路站号，裁切跨度后能够识别自己的灯。
- 本批新增6项正式回归，覆盖增减全局净空后的顶板和灯位、独立传入的施工配置、观景拱壳高度、封水开关的两个方向、洞内路口顶层岩浆及体积外流体、裁切跨度的灯位归属。配置漂移、预检漏层和灯位错位分别先失败后修复，证据为build/verification-j3-config-red.log、build/verification-j3-junction-red.log和build/verification-j3-lantern-red.log。离线封水夹具临时绑定真实水标签并在结束后恢复。
- 完整离线回归2770项和7项Fabric测试全部通过，跳过、中止和失败为零。Fabric构建、独立API验包和3项反向验包通过，见build/verification-j3-grade-complete4.log。已检查新增配置引用和参数传递的依赖变化，导入pathlogic到config由72增至74，全限定名pathlogic到config由9增至10、worldgen到pathlogic由10增至11，长坡模块使pathlogic到core由302增至304，相应基线按实际结果更新，生产双向依赖仍为29对。
- 本批新增长坡窗口的真实水平距离、三档GradeCap、桥跨切分、独立最短路、穷举可行性、端点填方接坡和旧失败快照兼容回归。正常DP、施工回落、固定走廊恢复和失败记录共用同一长坡窗口，旧构造器和纯数学夹具保持原语义。本批未运行GameTest，隔离服继续暂停。
- 当前1314份维护代码全部低于1000有效行，最大970行。797份生产Java共104212有效行，最大767行，当前维护性报告统计145个超8参数方法，不含构造器。证据为build/verification-j3-grade-sizes.log、build/source-size-audit/results.json及common/build/maintainability-report.md。
- DP主链已接入按实际水平距离计算的GradeCap长坡窗口，正常DP、施工回落、固定走廊恢复和失败快照保持同一份窗口。J3离线代码与回归闭环完成，本批补齐J4方向一致传播、回溯缓存及J5真实障碍投影和跨模式全幅验收。权重同目标比较与真实整路效果仍按J8、R7推进。

## 当前剩余任务与推进顺序

2026年12月10日合并两份独立算法审查。AG报告位于C:/Users/18364/.gemini/antigravity/brain/43f37889-c9f6-4540-8a2b-b0fab320e216/roadweaver-next-algorithm-audit-report.md，以下使用其A-01至A-10、EXP编号。另一份报告位于../_audit/roadweaver-next-audit-20261210/roadweaver-next-20261210-算法审查报告.md，以下使用其R3子项编号。相同问题按源码消费者与失败行为合并，报告的25/26项修复和6/7项部分修复采用不同归类，不相加为缺陷总数。

| 编号 | 顺序与范围 | 当前依据及交付内容 | 状态 |
| --- | --- | --- | --- |
| R1 | 贯通各阶段约束 | 两份报告已给出完整阶段与模式调用链。按J1至J7修复站距、跨度、路幅和失败恢复的具体断点，几何改变后更新相应输入。 | J1、J2主链修复及J3、J6部分断点已实施，其余见各项状态 |
| R2 | 真正旧版的算法与参数对照 | 已有旧编译产物对若干纯纵断面函数的合成及地形夹具对照。六拓扑、四寻路的整路同输入比较、完整15-pass链及源码可重建来源仍需补强。18份Frozen/Reference来自新仓中间版本。 | 部分完成，见J8及R7 |
| R3 | 混合算法与生成行为修正 | 采用现有分层流程增量修正的主方向，组合方向一致的寻路、受约束平滑、局部细网格及既有三维修复。具体算法与权重用同目标函数比较后决定。 | J4已补同一合成地形下独立坡权重和水倍率扫描，参数响应不能替代真实地图标定；J6负坡限搜索与最终接纳契约已核实，按需细网格、八方向实地偏差和R7整路效果仍待验证 |
| R4 | 包依赖与编排职责 | 原守卫统计26对。审计AST数据复算为生产imports口径26对，imports加全限定名且根包统一后29对，含测试和benchmark为44对。修正守卫源端与目标端根包归一，再按状态所有权逐对整理。 | 根包归一守卫及实际基线已修，29对生产双向依赖仍需按职责整理 |
| R5 | 长方法、长参数和重复决策 | 联合审查基线为147个超过8参数的非构造方法。最新`MaintainabilityReportTest`覆盖common与Fabric生产Java，记录807份文件、104947有效行及95个超过8参数的非构造方法，见`common/build/maintainability-report.md`。已拆分`TargetYComputation`、`LocalRouteSearch`和`SegmentPaver`的部分职责，`CoarseRouteSketch.build`由15参收敛为6参。`Road.SpanRange`已迁入`RoadSpanProfileOps`。`Road.tryGenerateRoadCandidate`删除23行无效状态回写，自动路线改良、初始剖面准备和施工涉水收尾分别提取至`improveAutomaticRoute`、`prepareInitialRoadProfile`、`prepareRoadForStructureFinalization`，主方法由约272物理行减至156物理行。`Road`不再保存未读取的`featureConfig`字段。就绪路径缓存已提取到同包`ReadinessPathCache`，复用`StructureConnection`作为快照键。程序桥、铺装和装饰按各自构件定义请求，移除逐层重复的长参数转发。程序桥入口继续删除未消费的路宽与随机源，施工端口只保留显式区块签名。程序桥实际写块已拆至同包`ProceduralBridgeConstruction`，消除6个超8参数方法；铺装工作对象构造器由10参收敛为3参，模板桥内部施工由9参改为2参，预测按共享投影对象分组，世界读写移至同包`WorldTemplateBridgeAccess`。隧道体积枚举已改用TunnelPlan三参数入口，实际落块拆至同包TunnelSectionConstruction，并删除两个无调用包内转发。F009粗高程搜索按请求、预算、接纳与邻格/高程展开收拢，移除4个超8参数方法，104组重构前后同输入回放一致。F010至F015进一步归集粗路径候选、结构修复、局部搜索、全幅水样和锁高求解输入，消除12个超8参数方法。Road的135有效行主事务经核读保留，求高入口直接消费所有者世界和配置。生产双向关系仍为29对。每份维护代码继续不超过1000有效行。 | 当前指标已刷新，职责拆分继续按阶段进行，见J9 |
| R6 | 中文注释语义与组织 | 合并AG的21处和另一报告A1至A24，按文件与语义去重后逐项修订。优先模式、坡度和距离单位、实际线程、取消、配置来源、返回值与副作用。说明注释全量中文，语言扫描与语义核读分别记录覆盖范围。 | 既往修订14份文件的单位、模式、职责及复杂度说明，本批随F010至F015核对候选顺序、输入所有权和取消恢复说明，其余语义继续按清单处理 |
| R7 | T5整路、客户端、旧档、实卡与性能 | 按下表保留实机范围。真正旧版整路、正式混淆客户端、真实旧档与GPU组合使用各自运行证据确认。 | 隔离服保持用户指定的暂停状态，尚未执行 |
| R8 | 当前源码与产物收口 | 此前批次已同步main，本批从9b513e9e完成F010至F015及J8严格端点对照，完整离线2842项与GameTest源码编译通过，本批源码使用本机凭证随批次提交同步GitHub。开发版本仍为0.9.321，最终发布产物继续单列收口。 | 批次源码继续同步，最终发布产物与源码对应待收口 |

先完成J1至J3的跨度、高程和单位修复，再围绕J4至J6处理方向代价、整幅生成与局部搜索。J7随恢复调用链合并处理，J8为算法与参数取舍补同输入证据，J9随触及模块整理。R7保持暂停，R8在代码批次完成后收口。

### 联合审查合并任务

以下条目均为待实现或待进一步验证。已确认问题只在对应功能反例翻转后更新状态。

| 编号 | 要达到的行为及具体工作 | 两份报告对应项 | 当前证据与状态 |
| --- | --- | --- | --- |
| J1 | 合路、裁切和跨度重算保持同一份物理角色。按实际语义保留隧道、借道、固定锚点等高度，补查ExistingRoadJunctionService和NetworkReuseMerger的改高出口。解决CULVERT与BRIDGE重叠，保留合法单站手绘TUNNEL并同步站序和端点。PROTECTED_GAP按不可施工角色处理。 | A-05、A-09，F-04/F-20/F-22 | 代码已修复，EXP-5a/b/c及涵洞裁切幂等、单站隧道旧路加载、路口和借道固定角色已入正式回归。整路效果归R7 |
| J2 | 末次修高使用实际地形样本和对应配置，普通路的挖填上限与施工一致。检查Road、开局定稿、路口、发布等出口，修复后重新确认可施工性及手绘固定意图。候选失败时恢复已有可用成果与匹配的走廊快照。 | A-05、A-09，R3-8，verify R4 | 实际地形精采、挖填界限、主要出口意图与施工复核、结构绕行失败恢复原稿及匹配快照已实施。纯几何入口仅修几何，物理入口显式传世界和采样缓存。整路实机归R7 |
| J3 | 统一真实水平距离、逐站高度、GradeCap窗口与两站坡限。TunnelEnvelopeCriterion读取调用阶段的实际站距，覆盖轴向、对角和稀疏输入。DP补齐与配置一致的长坡约束。统一地面、水面、河床、短跨及涵洞净空，并贯穿本轮施工配置快照。 | A-04，R3-2/R3-3/R3-9，F-13/F-25 | 隧道判据已接实际累计XZ距离与本轮软坡限，轴向、对角、稀疏站序及不对称引道回归通过。隧道施工配置快照已贯穿，顶层预检和裁切跨度灯位已补回归。新增 `ProfileGradeWindow` 与 `ProfileSlopeLimits`，按真实水平距离把GradeCap长坡边接入DP、回落、固定走廊和失败快照，桥面及跨越站切分长坡窗口。地面、水面、河床、短跨和涵洞净空已统一并由离线回归覆盖。整路施工效果归R7 |
| J4 | 平面传播、路径回溯与实际评价使用一致方向代价。先确定代价模型和单位，再推导适合该模型的传播和回溯。消除45度坡向退化及平地长波偏折。对适合拉直的局部段复用LOS，并保留障碍、路幅和工程代价约束。 | A-01/A-02/A-03，R3-4/R3-5/R3-11 | 当前以八邻域方向代价图传播替代原轴向Godunov更新，边权取方向二次型端点均值并乘真实边长，传播与回溯共用同一缓存。正交及斜向禁行边均按无向边缓存。平地等高短摆动由既有局部LOS候选处理，每个候选重建并通过完整施工验收才接纳。同一合成山丘、端点与算法下独立扫描坡权重0/1/4/16和水倍率1/1.25/1.5/1.75/2，默认坡权重1时水倍率从1升至1.25即由湿地路线转为干地路线，坡权重升高则爬升与坡度代价分量下降、路线变长。测试只证明该夹具上的代价响应，不能替代真实地形标定。此前一批完整离线回归2785项通过，本轮扩展套件2790项通过。八方向离散误差、真实地形权重标定及整路效果仍归J8/R7 |
| J5 | 把道路完整占地、垂直净空与施工条件用于生成、平滑和局部恢复。修补BandRouteSolver投影仅看粗网格点、纯边障碍导致整段退回的问题。默认LEGACY与显式DP使用同一物理可施工判据，并在冲突位置寻找可接续的局部解。 | A-07，R3-1/R3-6/R3-13，A-05 | 生产弹性带投影已复用真实边及方块障碍回调，粗步长单格禁区测试确认能在非粗格坐标局部绕开。LEGACY和DP均运行最终全幅修复和发布校验，物理冲突不会入库。此前一批完整离线回归2785项通过，本轮扩展套件2790项通过。实际结构、长路施工及种子效果仍归R7 |
| J6 | 起点与窄口失败时按需接入局部细网格，覆盖格点相位、端点接边、边内障碍及稀疏通道。LocalRouteSearch干地阶段耗尽自己的额度后，在总预算允许时继续水域、隧道或绕行。搜索剪枝覆盖接纳层允许的绕行长度，核对profilePerTwo=-1和候选后续求坡的一致性。 | A-06/A-08，R3-7/R3-10 | 干地与含水搜索已共享总额度，干地子额度耗尽后继续含水候选。已移除1.6/2.6提前剪枝，搜索覆盖现有接纳层的长度范围，平地绕墙反例已先红后绿。调用链核实负profilePerTwo只关闭搜索阶段坡剪枝，修坡、建筑、湖河接纳器仍检查候选坡度，新增四类接纳器拒绝超限候选回归。粗网格无路且同精度全走廊重试仍失败时，生产端沿端点走廊以128格细采半径从当前配置步长逐级减半至1格，默认8→4→2→1，成功即停止；搜索窗口同步限制在细采半径内。生产BAND求解器窄口回归验证8格失败、4格连通。格点相位、端点接边及真实世界效果仍归R7 |
| J7 | 保留各层已接纳候选，恢复失败、取消、缺采样和预算耗尽分别沿现有调用链处理。核对surface失败直接略过隧道、重复精采/求坡/重建跨度及拓扑近似造成的错误排除。仅在输入发生变化时重算依赖结果。 | A-08/A-09/A-10，R3-12/R3-13，F-33 | 地表候选未改善时仍继续接坡与隧道提示搜索，CoarseRouteChoices保留初稿。开局普通单路失败回传检查点草稿，有界拓扑补边不再因profileFailures提前跳过。接坡最多产出三条不同几何候选，粗地形查询复用采样会话。失败、取消及批次中断回放已覆盖。跨度提取由`EarlyTunnelProfileRecovery.solve`与最终`RoadPlanConsistencyService.reconcile`共用单路线复用上下文。输入版本包含站点中心与完整路幅、有效桥涵配置、维度海平面、地形场身份、地形缓存代际及河流会话可用/失败状态。仅匹配时复用，配置、几何或采样上下文变化时重算；提取期间发现缓存代际或河流会话状态变化时不发布该版本。失败计算不覆盖旧结果。命中、防误复用、会话降级、失败重试及采样期间输入变化回归通过。全量离线JUnit为2790项通过，0跳过、0中止、0失败，日志为`build/verification-j7-j9-regression.log` |
| J8 | 固化真正旧版的函数来源与可重建对照，完善旧拓扑、旧寻路及参数消费清单。混合算法比较保持地形、端点、路幅、障碍、工程约束和目标函数相同，单独比较权重变化，再比较搜索策略、耗时、内存、连通、坡度和工程量。 | R2全部，A-03/A-10，方案A/B/C及R3-14 | 旧参数去向、16种子原始路线及新版坡权重扫描已记录。共同回放现可按指定路宽、配置及障碍盒枚举正式施工体积，支持实际道路NBT与配套地形CSV，保留跨度及定稿高程。另以同一入口分别加载冻结旧仓四种寻路器与新版BAND，完成16种子、16次预热、三轮重复的实际调用耗时和调用线程分配量测量。新增`--measure-memory`记录JVM全部平台线程的累计分配量与各堆池峰值之和。堆池峰值和是含既存对象的JVM堆用量上界。各策略沿用自身目标函数，共同评分为后验评价。此前复跑冻结旧仓六拓扑入口，48组点场共288条结果，来源和出厂参数可重建。本批新增12组共享点位、2048/768格两档主边上限的168次正式入口回放。两档下新版与旧MST的逐组连通分量均一致，各有9/12组选边完全一致。整轮无超长边。本批再完成同点位、同参数的主拓扑加生产补连168次回放，768格档新版与旧MST均补入6条边并达到12/12组连通。本轮另完成三组存档高度图的45次真实寻路和15组同宽体积回放，west五种原始路线已共用新版正式整路修坡、求高、跨度协调和定稿角色入口，输出候选NBT并复读评分。BAND累计绝对高差86→22、长度275.301→354.125，四组候选通过，旧BASIC仍有整幅净空冲突。输入末端容差和BIDIRECTIONAL起点改高均已列入对照记录。此前完成east五组共同后处理及NBT体积回放。本批严格端点回放五组全部匹配，四组候选有效，旧BASIC保留原整幅净空冲突。BAND定稿220站、长度287.345格、累计绝对高差8格，单位站峰值1格、七格窗口坡度峰值1/7、整砖最大步高1格。此前末端78→79已定位于TargetY中值阶段空连接漏锁。三组严格回放共15条路线全部完成，west和east各四组候选有效、旧BASIC各保留原整幅冲突，extreme五组均因height-step-over-hard-limit拒绝。west的BAND七格窗口仍为3/7、GRADIENT为2/7，当前离线valid未检查该长坡指标。生产enforceGradeCap复跑后两者均无变化，最低锚点累计距离允许平路积存坡度额度。TargetYComputation.prepare施加坡限后，后续锁端点、桥隧及固定高度回座还缺任意七格长窗复核，两处继续作为待修项。真实地形拓扑、含水样本、冻结旧版完整后处理链、严格端点约束下的长坡修复、实际挖填、精确同时峰值内存及同搜索目标整路比较继续保留 |
| J9 | 修正结构守卫与基线，按职责处理包循环、长方法和长参数。合并两报告注释清单，修正StructureRepair日志净空参数、坡限配置文案与模式说明。核对反射死别名、Frozen来源banner、测试盲区及建世界错误栈等剩余疑点。 | R4/R5/R6，F-10/F-27/F-33，两报告结构与注释清单 | 根包归一、29对真实依赖基线及日志净空参数已修。`CoarseRouteSketch.build`由15参收敛为6参，地面、坡度、跨越规则使用领域分组记录；桥面净空由配置进入粗桥高程，浅水跨越沿用专用常量。更正隧道坡罚公式和Finsler用途注释，批次计数提取为`updateRouteBatchProgress`并移除未消费计时。本轮跨度复用上下文留在既有`PathSpanExtractor`，完整架构守卫通过，未新增跨包依赖或循环。更正`FinslerMetric`、`ObstacleField`与`ObstaclePotential`对离散传播、软代价和硬禁行边界的过时说明。已将纯XZ相交和路幅距离逻辑移入`CoarseRouteGeometry`，以`Segment`承载两条路段，移除9参数的`withinRoadWidth`。`Road.tryGenerateRoadCandidate`已依次抽出`improveAutomaticRoute`、`prepareInitialRoadProfile`和`prepareRoadForStructureFinalization`，保留结构裁切、单位站补齐、求坡、跨度回写、施工/涉水验收及结构定稿顺序；AST回归锁定阶段边界。模板桥配置快照已贯穿；反射表已移除55项死别名并覆盖保留的9项。程序桥、铺装与装饰施工请求已收拢，`ConstructionStationAccess`和世界适配器的超8参数方法均由5个降为0个。上一批生产超8参数方法144→131，有效代码减少37行；随后程序桥内部按单站职责拆分后131→125，生产有效代码再减少31行。本批模板桥收拢请求与预测输入后125→123，世界读写拆至同包`WorldTemplateBridgeAccess`，生产有效代码较`17f1224d`增加15行。桥面几何及接岸铺面仍由`BridgeBuilder`提供，实际世界写入由同包`ProceduralBridgeConstruction`执行。本批已形成[逐文件整理清单](docs/J9-逐文件整理清单.md)，94个初始候选已处理F001至F015共15项、判保留7项，另72项待核读，下一项F016。F005分开世界接入、区块事务及切片准备，并修复准备前释放空指针。F006将桥站体积拆至同包BridgeConstructionVolumes，原12参/138行入口改为单站索引/43行，桥墩尺寸和提前停止回归通过。F007正式体积枚举消费冻结TunnelPlan，公开9/11参兼容入口保留。F008将127行实际落块拆至同包TunnelSectionConstruction，最长阶段31行，删除两处无调用包内转发，修正计划状态及保护说明。F009将核心搜索归为单次Search，地表入口收为7参，预算、候选接纳、邻格及列高程分别负责自己的阶段，104组重构前后同输入回放一致。F010至F015进一步整理粗路径候选、结构修复、局部搜索、水样及锁高输入，修复地表无路跳过隧道和硬绕行的问题，144组局部搜索重构前后对拍一致。Road主事务保留发布及回滚顺序，computeTargetY最长入口收为7参。生产超8参数非构造方法123→107→95，807份生产Java共104947有效行，较9b513e9e净增24行。其余长方法、注释语义、包依赖所有权和参照独立性按该表继续处理 |

### J9 F010至F015候选、局部搜索与剖面输入整理

- 本批基线为9b513e9e，源码随批次提交同步GitHub。F010以CandidateSearch归集RawPathSearch输入，分开地表、接坡及隧道提示阶段，保留已接纳候选和总预算。新增回归核对取消后恢复外层缺坡测量与地形探针作用域，候选顺序及原有测量语义继续保留。
- F011以RepairSession和RepairWindow收拢结构修复输入，按地表、隧道及硬绕行阶段接纳候选。正式入口反例先复现地表无路后直接跳过后续候选的问题，再修正早退。5项回归覆盖后续候选、地表成功、全部拒绝、取消和输入不可用，核对端点、原始路径、拒绝见证及嵌套快照恢复，红例日志为build/verification-j9-f011-red.log。
- F012将LocalRouteSearch分为单次Search、预算、准备、扩展、接纳及折返检查。与9b513e9e原实现进行144组同输入对拍，包含108组普通输入和36组缺列异常输入，66组找到路线，结果及异常行为一致。水陆两趟顺序和总预算沿用原链路。
- F013以WaterSamples归集完整路幅水样、采样缓存、地形场及河流会话，桥跨提取消费同一组输入。新增3项回归分别覆盖冻结桥涵配置后全局变化仍用原快照、完整路幅侧列及湿列统计与中心回退、仅路幅变化触发缓存失效。河流降级与接岸未知列继续沿用原有覆盖。
- F014让Road.computeTargetY直接使用所有者世界和配置，最长入口9→7参，EarlyTunnelProfileRecovery等正式调用同步收敛。settleProfile删除未消费配置参数。135有效行候选主事务经核读保留，已有剖面准备、施工涉水收尾、结构定稿和自动改良阶段继续共用，发布、回滚、清理与统计顺序由现有入口回归约束。
- F015以RetainedSolve归集单候选锁高求解输入，外侧、走廊和平台恢复共享求解阶段。高度及锁定数组继续原地共享，重试和ThreadLocal嵌套恢复由原有回归继续覆盖。新增2项回归验证下游拒绝不重复求解、下游取消释放锁高作用域。
- 完整离线JUnit为2842项通过，0跳过、0中止、0失败，同一命令通过Fabric GameTest源码编译，日志为build/verification-j9-f010-f015-final.log。807份生产Java共104947有效行，较9b513e9e的104923行净增24行，超过8参数非构造方法107→95，生产双向包依赖29对。1347份维护代码全部满足1000有效行上限，最大为CoarseSurfacePreferenceTest的992行，日志为build/verification-j9-f010-f015-sizes.log。
- J9当前共处理15项、判保留7项、待核读72项，下一项F016村口接坡。隔离服保持暂停。

### J8 严格端点对照与当前长坡待项

- east严格回放五组端点全部匹配、四组候选有效，旧BASIC仍有原整幅净空冲突。BAND定稿220站、长度287.345格、累计绝对高差8格，单位站峰值1格、七格窗口坡度峰值1/7，整砖最大步高1格。此前末端78→79已定位于TargetY中值阶段空连接漏锁。
- 三组严格回放共15条路线已全部完成。west五组端点全部匹配，四组候选有效，旧BASIC保留原整幅冲突。BAND七格窗口坡度峰值3/7，GRADIENT为2/7，当前离线valid未检查该长坡指标。extreme五组均因height-step-over-hard-limit拒绝，平缓目标尚未收口。
- 长坡定位日志为build/verification-j8-west-grade-probe.log。再次直接调用生产enforceGradeCap，BAND为334站、0跨度、0修改，七格窗口仍为3/7，GRADIENT为340站、0修改，仍为2/7。15个零高度后接1、2的17站最小输入也原样返回，末七格升高2格。另以15站全零、末端锁定高度2调用生产closePinnedGrades，得到12个零后接1、1、2，索引7至14的七格窗口升高2格，后处理缺口也已有生产函数反例。
- 待修切口包括enforceGradeCap的最低锚点累计距离算法。平路可积存坡度额度，缺少任意七格窗口约束。TargetYComputation.prepare施加坡限后继续lockBoundaries，LEGACY主动隧道、桥梁和海底跨度、端点回座及closePinnedGrades只复核相邻或隔站坡度，缺少长窗复核。本批保持该问题为未完成项。

### J9 F009粗高程搜索阶段历史记录

- 本批从已同步的dadc6198继续F009。搜索核心统一接收SearchRequest，地表原稿、倍率及缺高使用SurfaceSearch，启发式目标与坡度估价归RemainingCost。单次Search分开预算让渡、候选接纳、邻格检查及列内高程展开，原209有效行主方法拆为19行编排和最长78行阶段。删除无调用的11参私有转发，地表入口9→7参。坡限配置沿用原限幅公式，移除吞掉全部Throwable的兜底。
- 807份生产Java共104923有效行，较dadc6198净增84行，来自显式搜索状态及阶段边界。超过8参数的非构造方法111→107，CoarseHeightAwarePlanner为649有效行。禁区和巨树掩码的显式持有使导入引用planning到pathfinding为54→55、pathlogic为36→37，实际双向依赖仍为29对。新增说明均为中文。
- 与dadc6198原实现完成104组同输入对照，57组有路线，路径、候选接纳顺序、展开数、追加额度和缺采边数全部一致。夹具位于忽略目录build/f009-replay，日志为build/verification-j9-f009-diff.log和最终套件日志中的F009-DIFF记录。冻结旧版算法的证据范围仍以J8为准。
- 完整离线JUnit为2827项通过，0跳过、0中止、0失败，GameTest源码编译通过，见build/verification-j9-f009-final.log。该命令同时复跑east五组正式后处理及共同体积评分，summary.json和五份NBT摘要与dadc6198批次一致。1344份维护代码均满足1000有效行上限，最大992行，见build/verification-j9-f009-sizes.log。清单已处理9项、判保留7项、待核读78项，下一项F010。隔离服继续暂停。

### J8-J9 隧道计划与east整路定稿候选

- 本批从8c3bdfd1继续，J9完成F007和F008。正式隧道条件体积枚举使用TunnelPlan、方块查询和访问者三参数，断面、顶板、角色及封水设置共用冻结计划，公开9/11参数入口保留显式覆盖语义。实际洞内、壳层、封水及照明落块归同包TunnelSectionConstruction，最长阶段31有效行，RoadTunnelBuilder继续负责预检、邻块可用性检查和计时入口。
- 删除两个零调用的包内prepareSpanState/preflight转发重载，中文注释改为当前保护截断、相邻铺面与区块归属规则，并修正TunnelPlan.active的待施工状态描述。807份生产Java共104839有效行，较8c3bdfd1净增34行，超8参数非构造方法112→111，双向包依赖29对。导入基线pathlogic到compat为22→23、config为77→79，新增引用逐文件核对，同时全限定引用20→18、9→7并收紧基线。
- J8补齐east五组整路候选及共同体积对照。四组通过候选检查，旧BASIC在485/632站仍有整幅净空冲突。BAND长度272.189→287.345、累计绝对高差6→7、离散峰值0.200→0.707，末端抬高1格。五份NBT两次输出摘要一致，体积枚举均完整，BAND可能施工块数8291。后处理共用新版入口，严格端点、extreme、含水及建筑、旧版完整后处理和实际写块继续保留，详见[存档地形同输入对照](docs/J8-存档地形同输入对照-20261211.md)。
- JDK21完整离线JUnit为2827项通过，0跳过、0中止、0失败，GameTest源码编译通过，日志为build/verification-j8-j9-f007-f008-final.log。1344份维护代码最大992有效行，见build/verification-j8-j9-f007-f008-sizes.log。east复跑及体积评分日志为build/verification-j8-east-profile-objective-final.log。隔离服继续暂停，94项初始候选已处理8项、判保留7项、待核读79项，下一项F009。

### J8-J9 桥体枚举与west整路定稿候选

- 本批从265c0912继续，J9完成F006。RoadConstructionVolumePlanner的12参数、138有效行桥体入口移入同包BridgeConstructionVolumes，共享Geometry、Context及访问者，单站编排43有效行。模板、甲板、支撑、路缘、侧净空、程序墩和水下玻璃壳层按职责核读。桥墩顶部仍在脚底下两格，河道墩宽及拒绝后停止模板墩观察由新增行为回归覆盖。
- 主规划器730→520有效行，新桥体文件242行，本批生产净增32有效行。806份生产Java共104805有效行，超过8参数非构造方法113→112，双向依赖29对。拆分新增重复导入按文件核对后更新基线。94项初始候选中已处理6项、判保留7项、待核读81项，下一项F007隧道施工体积枚举。
- J8新增savedRouteProfileReplay，五份west真实原始路线共用当前新版正式精采修坡、求高、跨度协调和最终角色入口，逐阶段记录高程、跨度及端点，导出正式CODEC的NBT。4组通过候选检查，旧BASIC在155/162站仍有整幅净空冲突。BAND原始离散坡度3.536，后处理候选降至1.0，累计绝对高差86→22，长度275.301→354.125。跨度重建的一段隧道经明挖安全复验转为路堑。
- 五份候选NBT复读后的共同体积枚举均完整，BAND可能施工块数8873，旧BASIC/BIDIRECTIONAL/GRADIENT/PF分别56925/9813/9897/9926。失败候选保留并如实计分，单位站峰值仍需结合半砖及长坡评估。输入端点容差、BIDIRECTIONAL起点改高和列高模型限制见[存档地形同输入对照](docs/J8-存档地形同输入对照-20261211.md)。冻结旧版各自完整后处理、含水及建筑样本、实际写块和R7实机继续保留，隔离服暂停。
- JDK21完整离线JUnit共2825项通过，0跳过、0中止、0失败，同命令完成GameTest源码编译。日志为build/verification-j8-j9-f006-final.log。1343份维护代码全部不超过1000有效行，最大992行，见build/verification-j8-j9-f006-sizes.log。整路候选及共同体积见build/verification-j8-west-profile-objective-final.log，结果和输入摘要见build/j8-saved-west-profile/summary.json。

### J8-J9 区块施工与存档地形对照

本批基线为cfbc9aa3，隔离服保持暂停。

- F005按职责拆至同包的PathFeature、RoadChunkConstruction和RoadSliceConstruction。世界生成与已加载回填仍共用入口和配置快照，区块事务统一处理计划刷新、拒建落盘、装饰、版本校验、台账及预留释放。切片迭代13→1参，单片施工11→2参，84行执行和55行准备分别核对。施工认领仍使用输入版本及站序，共桥证据每轮重建，模板桥接岸收尾后再结案。
- 修复空计划或不可用计划在prepare之前退出时完成集合未初始化、释放阶段空指针覆盖原结果的问题。集合在事务创建时初始化，真实Access的延后及准备前取消回归通过。冻结事务文本保持原样，AST守卫改查实际事务与切片文件，热路径守卫覆盖三份入口文件。
- 当前805份生产Java共104773有效行，较cfbc9aa3增加51行。超过8参数的非构造方法115→113，双向包依赖29对。拆分导致worldgen的配置、模型、装饰、施工和持久化导入分别为7、19、3、22、8处，相关全限定施工引用10→1，基线已按实际文件更新。94份候选已处理5份、判保留7份、待核读82份，下一项F006为桥体施工体积枚举。
- J8新增SavedTerrainExport及sharedSearchBenchmark的地形CSV、显式端点和原始路径导出。三组存档高度图分别覆盖两个普通地形区域和一个含高空结构区域，新旧均读取相同输入及端点，步长4，每策略预热2次、重复3次，共45次真实寻路，全部产出原始路线。15组各自重复结果一致，旧仓HEAD及工作区保持冻结。
- 15组路线以坡权重1、路宽5、默认施工配置和空障碍盒进行后验评分及正式体积枚举。高空结构样本首次回放缺少边缘路肩样本，扩大为512格场并逐列验证原65536列一致后，五种算法统一重新评分。最终15组体积枚举完整。west中BAND原始峰值坡度3.536，高于旧POTENTIAL_FIELD的0.177，需要继续定位整路修坡与跨度阶段如何消费该路线。east中BAND共同代价273.828，旧POTENTIAL_FIELD为384.098。详细输入摘要、15组数据、失败补跑与重跑命令见[存档地形同输入对照](docs/J8-存档地形同输入对照-20261211.md)。
- 本批2823项离线JUnit通过，0跳过、0中止、0失败，GameTest源码编译通过，日志为build/verification-j8-j9-f005-final.log。1340份维护代码均符合1000有效行上限，最大992行，日志为build/verification-j8-j9-f005-sizes.log。匹配定稿道路、真实挖填、含水及正式结构障碍样本、精确同时峰值内存和同搜索目标整路比较继续保留。

### J7-J9 上批清单与纵断面整理记录

本批基线为本地与远端共同的432a1ddc，隔离服保持暂停。

- J9新增[逐文件整理清单](docs/J9-逐文件整理清单.md)。803份生产Java初始扫描中，65份含123个超8参数非构造方法，45份含超过100有效行的方法，两类合并94份候选。100行用于定位核读入口，文件上限仍为1000有效行。7份按Minecraft重写签名、配置元数据、数学接口或公开兼容性保留。其余按依赖与施工链顺序处理，每项列出文件、方法、基线行号、规模、行动及状态。另列两报告合并后的29份注释文件、29对双向包依赖的全部实际引用文件及冻结参照余项。
- 维护报告新增完整方法JSON，记录实际语法树声明位置、词法有效行、参数、构造器和Javadoc。架构守卫复用实际依赖解析生成逐文件双向引用JSON，统计范围与现有守卫一致。
- 按顺序完成F001至F004。TargetProfileRepair的5个长参数私有方法归入RepairWindow并删除两层转发。TargetYComputation生产入口分为道路输入与求坡选项，184行编排拆为75行采样准备、64行DP候选和105行主编排，公开12参数兼容入口保留原默认值。TargetProfileSolver的109行求解拆为62行编排和59行窗口准备，12参数失败记录改为请求、窗口、冲突和输出4参数。EarlyTunnelProfileRecovery复用已有Context，11参数恢复入口改为4参数。原地形、跨度回写、固定高度、覆土、桥涵下界、整格许可、取消、失败见证及计时顺序均经现有回归覆盖。
- 当前生产Java仍为803份，共104722有效行，较432a1ddc增加82行。超8参数非构造方法123→115，生产双向包依赖29对。失败诊断使用已有TaskFailures导入，pathlogic到util的全限定引用基线17→16。清单已处理4项、判保留7项，余83个候选待核读，下一项为F005区块施工准备与切片施工。
- J8共同回放增加supplemented阶段，点位补全和补边均调用对应仓库的生产方法。旧仓使用RoadPlanningService.collectComponentPoints和KNNPlanner.connectComponents，新版使用PlanningBoundsOps和ComponentConnector。旧拓扑插入的节点参与补连。无既有道路且主拓扑为空时保持正式入口的提前返回。主边和补连边分别按各自限长统计，日志输出阶段、参数、输入摘要和实际类来源。
- 沿用12组点位、两档2048/768格主边上限，新旧均使用1536格补连上限、35度最小夹角、3的连接度上限，新增168条生产入口结果。补连后新版和旧MST两档均12/12组连通，各有9/12组选边摘要一致。768格档两者各新增6条边，各档平均边长差仍为3.540格。全部结果无孤立输入点及超长边，旧DELAUNAY的768格档有4组保持多连通分量。
- 本批完整离线JUnit为2818项通过，0跳过、0中止、0失败，同一命令完成GameTest源码编译，日志为build/verification-j8-j9-inventory-profile-final.log。1337份维护代码均不超过1000有效行，最大992行，见build/verification-j8-j9-inventory-profile-sizes.log。新增回归核对主边/补边不同限长，以及空主拓扑时的正式提前返回。真实地形、匹配定稿道路、施工配对、实际挖填、同时峰值内存和同搜索目标整路对照继续留在J8/R7。

| 规划器 | 2048格档连通组数 | 768格档连通组数 | 两档新增补边数 |
| --- | --- | --- | --- |
| 旧KNN | 12/12 | 12/12 | 34 / 36 |
| 旧DELAUNAY | 12/12 | 8/12 | 0 / 2 |
| 旧RNG | 12/12 | 12/12 | 0 / 6 |
| 旧MST | 12/12 | 12/12 | 0 / 6 |
| 旧SNAP_BRANCH | 12/12 | 12/12 | 0 / 35 |
| 旧ALPHA_MODEL | 12/12 | 12/12 | 4 / 7 |
| 新PIPELINE | 12/12 | 12/12 | 0 / 6 |

本批明细为build/j8-supplemented-topology-{legacy,pipeline}-{2048,768}.csv，对应日志以verification-j8-supplemented-topology开头。四份CSV按legacy-2048、pipeline-2048、legacy-768、pipeline-768排序的SHA-256分别为e7ecc6880512ece20b0909c3f17ee7ad60f6ce8014aa4087afe13d5f45c345f4、aeff0a3d26b42ff0c3bcc2a98efc9ca5993e03afa02a81d1c9b44587425cff20、9639ba19133bef84b0f8585140c7b937f1c10cb2a9c6fce85530086548ec8fa3、17cbe94b364b19e586141890b6681e1635555155c2cdfbcd9172c0f34b32575a。输入JSON摘要仍为3287af33564d2da8504c8540dfb38974177b661c9269ff9e23ecc6245a4d309a。此阶段使用平坦零高地形和空既有道路集合，区域边界裁切、存储合并和道路施工仍需对应阶段验证。

使用JDK21，在旧仓及新仓分别执行以下命令。768格档将max-edge及输出文件名中的2048改为768，沿用同一输入文件。

~~~powershell
.\gradlew.bat -I ../roadweaver-next/scripts/audit/shared_topology_replay.init.gradle :common:sharedTopologyReplay '-PsharedBenchmarkClasses=D:/云游四海-Mod源码/roadweaver-next/common/build/classes/java/test' '-PrqArgs=--mode legacy --stage supplemented --cases-file D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-cases.json --out D:/云游四海-Mod源码/roadweaver-next/build/j8-supplemented-topology-legacy-2048.csv --max-edge 2048 --join-max-edge 1536 --join-min-angle 35 --join-degree-cap 3' --offline
.\gradlew.bat :common:sharedTopologyReplay '-PrqArgs=--mode pipeline --stage supplemented --cases-file D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-cases.json --out D:/云游四海-Mod源码/roadweaver-next/build/j8-supplemented-topology-pipeline-2048.csv --max-edge 2048 --step 8 --join-max-edge 1536 --join-min-angle 35 --join-degree-cap 3' --offline
~~~

以下保留此前各批的实施和验证记录。

- J8新增`sharedTopologyReplay`。冻结旧仓导出原始点位，两边读取同一JSON并输出其SHA-256和实际规划器类来源。新版仅替换平坦地形读口，布局、测地矩阵、限长与选树调用正式`PipelinePlanner.plan`。本批12组点位来自旧`TopologyHarness.synthetic`固定种子20261015，点场边长2048、最少16点，输入摘要为`3287af33564d2da8504c8540dfb38974177b661c9269ff9e23ecc6245a4d309a`。分别以2048、768格主边上限运行旧六拓扑与新版，共168条结果。评价阶段为平坦零高地形下的主拓扑，旧算法各自的度数、夹角与交通目标由原实现消费，新版测地网格步长为8。后续补连和整路施工需另行配对。
- 2048格上限下，新版与旧MST均12/12组连通；768格下均7/12组连通。两档的逐组连通分量均一致，各有9组选边摘要一致，另3组因离散测地选边不同，每档12组的新版水平总边长平均增加3.540格，单组增幅最大0.323%。所有结果均无超长边。独立指标按输入点与规划器插入节点共同建图，区分输入点有边、孤立点和完整连通，并归一无向重复边。三项回归覆盖覆盖率与连通的区别、插入节点与反向重复边，以及正式命令实际报告孤立输入点。
- J9模板桥通过`PlacementRequest`携带本站几何、定稿脚底高度及区块，施工访问端口直接传递请求。内部施工入口9→2参，正式世界入口使用世界、配置及请求3参。投影范围用`ProjectionBounds`表达，预测共享数据归`TemplateProjection`。世界查询、保护、净空与落块适配移至同包`WorldTemplateBridgeAccess`。模板桥文件602→570有效行，世界适配器49行。原公开长签名作为兼容入口，当前生产超8参数的非构造方法125→123。生产Java803份、104640有效行，较`17f1224d`增加15行。
- 中文注释已按模板桥当前职责重写，补充预测与施工的投影范围、桥台回退及世界适配器边界，删除桥口缺板的历史流水账。原世界适配器测试改为直接调用同包类型。冻结站循环只适配请求签名，站点事件、随机消费、取消、拒建及重试继续由正式回归检查。拆分新增重复导入逐项核对，imports基线`pathlogic -> config`76→77、`pathlogic -> core`308→309、`pathlogic -> structures`2→4，移除两层Line转发后`pathlogic -> util`21→19，生产双向依赖29对。
- JDK21完整离线JUnit 2816项通过，0跳过、0中止、0失败，同一命令完成`:fabric:compileGametestJava`源码编译。日志为`build/verification-j8-j9-topology-template-final.log`。1337份维护代码全部不超过1000有效行，最大992行，见`build/verification-j8-j9-topology-template-sizes-final.log`。隔离服保持暂停。

| 主拓扑入口 | 2048格下连通组 / 12 | 768格下连通组 / 12 | 768格下孤立输入点总数 |
| --- | --- | --- | --- |
| 旧KNN | 0 | 0 | 10 |
| 旧DELAUNAY | 12 | 7 | 1 |
| 旧RNG | 12 | 7 | 1 |
| 旧MST | 12 | 7 | 1 |
| 旧SNAP_BRANCH | 12 | 7 | 35 |
| 旧ALPHA_MODEL | 8 | 6 | 1 |
| 新PIPELINE | 12 | 7 | 1 |

同输入明细为`build/j8-shared-topology-{legacy,pipeline}-{2048,768}.csv`，四份日志为`build/verification-j8-shared-topology-{legacy,pipeline}-{2048,768}.log`。结果按完整端点图计数，旧算法插入的中间点也参与连通分量统计。共享点位导出和2048格回放可用JDK21分别在冻结旧仓、新版根目录重跑。768格回放将两条命令的`--max-edge`及输出文件名中的2048改为768，沿用同一输入文件。

```powershell
.\gradlew.bat -I ../roadweaver-next/scripts/audit/shared_topology_replay.init.gradle :common:sharedTopologyReplay '-PsharedBenchmarkClasses=D:/云游四海-Mod源码/roadweaver-next/common/build/classes/java/test' '-PrqArgs=--mode legacy --export-cases --cases-file D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-cases.json --out D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-legacy-2048.csv --max-edge 2048' --offline
.\gradlew.bat :common:sharedTopologyReplay '-PrqArgs=--mode pipeline --cases-file D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-cases.json --out D:/云游四海-Mod源码/roadweaver-next/build/j8-shared-topology-pipeline-2048.csv --max-edge 2048 --step 8' --offline
```

- J9上一批把程序桥实际写块移至同包`ProceduralBridgeConstruction`，一次施工持有映射后的断面、当前区块、配置及材料。`BridgeBuilder`保留共享甲板/中心灯几何与接岸收尾，施工规划器直接传递已有`SegmentRequest`。桥身相位按存档站序、桥墩间隔按接段索引计算。中心灯沿桥线里程定位，缺少桥线时沿用接段索引。预检及落块顺序保持对应。铺装工作对象直接接收`PaveRequest`，构造器10参降至3参。生产超过8参数的非构造方法131→125，802份生产Java共104625有效行，较`05506b89`净减31行。
- 新增5项实际施工回归，覆盖桥面脚底高度、桥身/桥墩独立相位、护栏连接方向、跨块裁切、弯桥一次映射和补板、侧清起算层。删除两项已由实际落块覆盖的源码字符串守卫。完整离线JUnit为2813项通过，0跳过、0中止、0失败，日志为`build/verification-j9-bridge-work-delivery.log`，同一命令完成`:fabric:compileGametestJava`。1331份维护代码全部不超过1000有效行，最大992行，见`build/verification-j9-bridge-work-sizes.log`。
- 拆分后的几何与施工文件共用既有类型，imports计数按文件产生重复引用。逐项核对后`pathlogic -> config/core/decoration/util`分别由75/306/22/20变为76/308/23/21，生产包关系与29对双向依赖保持原基线，架构守卫通过。新增及修订说明使用中文。
- J8上一批直接运行冻结旧仓`2c6547a6`的`TopologyHarness`与真实`NetworkPlannerFactory`，出厂KNN、DELAUNAY、RNG、MST、SNAP_BRANCH、ALPHA_MODEL均被调用。测量台固定种子20261015，48组均匀/聚簇/抖动网格点场，边长8192，共288条结果且无`FAILED`行。主边上限2048格，补连边上限1536格、最小夹角35度和度数上限3，保留旧入口的空主边处理及补连步骤。日志为`build/verification-j8-legacy-six-topology.log`，明细为`build/j8-legacy-six-topology.csv`，SHA-256为`6cd44c20dab065feaca37c4710760b27f2dd2d43deda5e6194cec856de72cdf3`。

| 旧拓扑出厂入口 | 结果数 | 整图连通组数 | 输入点平均覆盖率 |
| --- | --- | --- | --- |
| KNN | 48 | 10 | 99.503% |
| DELAUNAY | 48 | 26 | 99.781% |
| RNG | 48 | 26 | 99.781% |
| MST | 48 | 26 | 99.781% |
| SNAP_BRANCH | 48 | 26 | 99.616% |
| ALPHA_MODEL | 48 | 23 | 99.781% |

点覆盖率统计有连边的输入点，整图连通使用包含中间节点的`components == 1`。此前48组点场覆盖有限长拓扑选边及补连。本批另以共享12组点位完成主拓扑对照，后续补连和真实整路结果仍待配对。旧KNN的出厂参数为k=2、alpha=1.8、夹角40度、度数上限2。SNAP_BRANCH沿用投影区间0.10至0.90、拆分伸长1.20、接边偏置-6和700点回退上限。ALPHA_MODEL沿用alpha=0.55、虚点间距200、最多600虚点、每城4趟、6邻居及交通缩放1000。以上参数在冻结旧仓入口实际消费，新版参数去向继续按J8核验。

使用JDK21在冻结旧仓根目录可重跑本次六拓扑测量。

```powershell
.\gradlew.bat :common:topologyHarness '-PrqArgs=--synth 48 --synth-span 8192 --compare --out D:/云游四海-Mod源码/roadweaver-next/build/j8-legacy-six-topology.csv' --offline
```

- J8内存观测已在新旧真实寻路入口完成，日志为`build/verification-j8-search-memory-band.log`与`build/verification-j8-search-memory-legacy.log`。沿用16种子、16次预热、三轮重复，每策略48次。旧BASIC、旧BIDIRECTIONAL、旧GRADIENT、旧PF、新BAND的全JVM平均分配依次为22.480、25.830、27.090、31.770、14.500MiB，最大堆池峰值和依次为231.86、235.87、251.88、267.91、385.39MiB。峰值和包含各运行时此前存活的对象，各策略使用自身目标与预算。这批值只描述本次合成样本及相应JVM，不推定道路独占内存或真实世界表现。首次未开启堆池观测的耗时表继续保留。
- 本批JDK21完整离线JUnit为2810项通过，0跳过、0中止、0失败，日志为`build/verification-j8-j9-construction-memory.log`，同一命令完成`:fabric:compileGametestJava`源码编译。全语言1330份维护代码的有效行均不超过1000，最大992行，日志为`build/verification-j8-j9-construction-memory-sizes.log`。施工整理单独验证的2809项与GameTest源码编译见`build/verification-j9-construction-requests-final.log`。隔离服继续暂停。
- 施工边界直接传递既有`SegmentPaver.PaveRequest`，程序桥和装饰分别由`BridgeSegmentPlanner.SegmentRequest`与`DecorationPlanner.PlacementRequest`承载本站输入。请求定义留在各自构件，世界适配器原样转发。移除铺装、求坡、隧道和洞壳端口的内部重复重载，正式调用显式携带区块。程序桥移除两个未消费参数，正式入口及离线、GameTest调用方已迁移。桥面脚底高程、配置、材料、拒建记录、明挖与洞身模式由站点回放逐项检查，AST守卫继续检查区块归属及临时缺列时撤回认领。
- 冻结站循环只适配领域请求与显式空区块参数，原循环分支保持原样。4种模式、1至24站批量的事件与随机消费对拍继续运行，失败、取消、保护拒建及重试场景沿用生产执行器。装饰去重说明改为世界内底座登记语义。
- J8增加可选JVM内存观测。`jvmAllocatedBytes`使用JDK全部平台线程累计分配计数，覆盖调用期间的后台线程分配。`heapPoolPeakUpperBytes`在每次寻路前重置各堆池峰值，随后求峰值之和，包含区间前已存活对象。该值的各池峰值时间可能不同，精确同时峰值及堆外/GPU内存继续待测。内存开关关闭时新增指标输出`-1`。正式BAND命令回归比较开关两态的站数、长度、坡度和湿地结果，并核对分配计数覆盖范围。
- 模板桥净空、灯距与桥墩改用`PathFeature`本片段已有的配置快照，经`WorldConstructionStationAccess`传至模板施工。原公开入口在调用时捕获配置，新增显式快照重载用于正式施工。动态回归覆盖相反的全局灯距/桥墩开关、墩距及最大深度，并通过正式世界适配器实际清障核对2格与6格净空。两种桥梁测试共用`BridgePlacementWorld`，按文件职责保留各自断言。
- J9修正`DenseFmmReference`内部仍声称连续负梯度、无45度量化及Godunov离散的过时说明，使其与文件头和八邻接实现一致。移除求坡预算及体积配置构造器中的迁移流水账，改写为当前调用契约。模板桥新增配置导入使`pathlogic -> config`的imports基线74→75；配置全限定名仍为9处，`worldgen -> pathlogic`全限定名11→10，29对生产双向依赖保持原基线。生产Java801份、104693有效行，较`9a659d6b`增加22行。为保留原公开入口并增加显式配置重载，超8参数非构造方法由143变为144，后续按施工请求职责继续收敛。
- J8的`sharedRouteObjectiveReplay`增加`--width`、`--obstacle-file`、`--config-file`，以及`--road-file`配套`--terrain-file`的持久道路回放。原始路线模式按原Y补单位站和完整路幅，阶段标记为`raw-ground-projection`；NBT模式读取正式编解码器，阶段标记为`persisted-profile`，不重新求坡。统计主施工体积的列与三维区间并集、地层/水体/空气交集及障碍交集，落块扫描带单列。高度模型与可能施工体积不足以推导真实挖填量。已补路肩障碍、重复站/障碍去重、负坐标、水层分区、实际targetY消费、保护缺口及缺少路肩地形样本的回归。
- 种子0、宽5、默认施工配置、坡权重1的原始路线投影，旧PF为1873个补齐站、11209列、67254个主施工体积方块，新BAND为927站、6384列、38304个方块。旧/新地层交集为22075/10439，水体交集为54/1828，落块扫描带分别1445961/823536。两者仍是原始地表投影。日志为`build/verification-j8-construction-legacy-seed0.log`与`build/verification-j8-j9-template-delivery.log`。
- 新增`sharedSearchBenchmark`，通过同一个测量类适配旧7参数和新6参数真实寻路入口。旧仓用`scripts/audit/shared_search_benchmark.init.gradle`追加测量类，生产类及合成地形优先从旧仓类路径加载，日志输出真实加载来源。两份`SyntheticTerrain.java`的SHA-256同为`02ae4f3192ac3d6b77161b13a8c50a6894b244799af79141a482b0a2622a9291`。JDK21.0.5、step=4、端点(64,64)至(960,960)、原始寻路宽1，每策略预热16次后测16种子三轮，共48次；旧入口沿用50000扩展预算，新入口沿用自身预算。每次只计`findRawPath`的调用时间，地形/配置创建及后验质量统计在计时外。

| 实际策略 | 产生非空原始路径的次数 / 48 | 首轮测量中位毫秒 | P95毫秒 | 调用线程平均分配MiB |
| --- | --- | --- | --- | --- |
| 旧ASTAR_BASIC | 36 | 106.280 | 155.700 | 22.480 |
| 旧ASTAR_BIDIRECTIONAL | 12 | 204.420 | 252.760 | 25.830 |
| 旧GRADIENT_DESCENT | 48 | 157.420 | 198.260 | 27.090 |
| 旧POTENTIAL_FIELD | 48 | 202.300 | 237.740 | 31.770 |
| 新BAND | 48 | 39.320 | 43.580 | 13.000 |

- 测量日志为`build/verification-j8-search-benchmark-legacy.log`与`build/verification-j8-search-benchmark-band.log`，同入口额外复跑记录在`build/verification-j8-j9-all-final.log`。上表保留首次测量，各策略仍使用各自代价；原始路径非空尚未经过完整求坡和路幅验收。分配量来自JDK线程分配计数，覆盖调用线程，峰值堆和后台线程内存继续待测。上述数据只描述本组合成样本。冻结旧仓仍为`2c6547a6`且工作区干净，隔离服保持暂停。
- 持久道路的离线体积回放使用高度柱模型，模板提供器采用程序桥兜底，块级读取沿用纯几何上下文的实心默认值，输出明确标注这三项范围。真实模板、洞内空腔及世界边界细节仍需配套世界快照核对，不能据体积估算推定实地施工结果。
- 新增持久模式完整命令入口的地形/配置/障碍文件连用回归后，完整离线JUnit 2809项通过，0跳过、0中止、0失败，见`build/verification-j8-j9-all-delivery.log`。前一轮2808项及新旧回放验证见`build/verification-j8-j9-template-delivery.log`。全语言1329份维护代码均不超过1000有效行，最大992行，见`build/verification-j8-j9-template-sizes.log`。测量入口后的全量复跑见`build/verification-j8-j9-all-final.log`。

- 程序桥水下走廊挂灯改用传入的施工配置，灯距与玻璃顶板高度来自同一快照。正式`BridgeSegmentPlanner.processSegment`入口的两个动态反例先确认漏灯和多灯，再由修复翻转。内部`BridgeBuilder.placeSegment`删除未读取的`roadWidth`与`random`参数，调用方同步精简。`pathlogic -> config`全限定名依赖由10处降为9处，守卫基线已收紧。完整离线JUnit 2800项通过，0跳过、0中止、0失败，日志为`build/verification-j9-bridge-snapshot-final.log`，反例日志为`build/verification-j9-bridge-snapshot-red.log`。全语言1324份维护代码均不超过1000有效行，最大992行，见`build/verification-j9-source-sizes.log`。生产Java801份、104671有效行，本轮两批共净减51行。该批列出的模板桥配置余项已由上方本批施工适配器贯穿及动态回归补齐。
- 就绪扫描的近期路径缓存提取到同包`ReadinessPathCache`，连接键复用`StructureConnection`并冻结两端坐标。正路径、空路径和缺路径均按原两秒窗口刷新，实际持久路径查询仍由门面提供。新增刷新边界、方向/高程/状态隔离、列表快照、查询异常重试和清理后迟到结果隔离回归。密度图反射表删除55项零消费别名，保留`BlendedNoise`八字段与末地岛噪声字段共9项，测试覆盖这9项及record顺序、字段类型/序号读取。正式混淆客户端与实卡仍归R7。同步修正就绪容量、河流供给及复用指纹注释，移除历史现场叙述。完整离线JUnit 2798项通过，0跳过、0中止、0失败，日志为`build/verification-j9-readiness-reflection-final.log`。生产Java801份、104673有效行，较上批净减49行，143个超过8参数方法，架构守卫原基线通过。
- J8参数映射已按消费位置归类。`aStarStep`对应新版`pathGridStep`但新版只表示搜索网格间距，精细几何由弹性带处理。旧`aStarMaxSteps`、四个旧算法枚举、`braidAllowJunctionCross`以及旧势场专用的`contourDiscount`、`gradientAlignPenalty`、`pfWaterBasePenalty`、`waterProximityCost`、`contourFollowWeight`、`contourFactorFloor`、`contourBonus`、`elevationSegmentedCost`、`elevationGentleMax`、`elevationGentleWeight`、`elevationSteepWeight`、`elevationCliffThreshold`、`elevationCliffWeight`、`biomeCostPlains/Forest/Mountain/Swamp/Desert`、`deviationFreeRadius`、`deviationSquared`、`deviationHardCap`、`nearWaterDecayRadius`、`nearWaterDecayRate`、`accumulatedSlopeWindow`、`accumulatedSlopeWeight`及`slopePenaltyByLength`在新版主源码没有对应消费；旧JSON键由当前Gson解码忽略。`biomeCostWater/Other`与`biomeWeight`仍进入BAND水陆差价，细分群系代价已收敛为水与非水。软硬坡限与坡罚进入桥隧经济判据，不直接控制初始BAND的主要坡度代价。移动、稳定性、近水、启发和偏离参数主要被粗高程、局部寻路或盘山回退使用。方向曲率参数服务盘山回退，braid与corridor参数服务合路/走廊修复。新增`finslerGradeWeight`、`finslerObstacleWeight`和`elasticBandStiffness`分别控制BAND坡代价、软障碍代价及弹性带保形。
- 新旧原始中心线基准使用相同的合成地形、端点(64,64)至(960,960)、步长4、种子0–15及同一`RouteQualityMetrics`。地形、地形场和指标源码SHA-256在两仓逐一相同。两边16/16连通。旧势场平均长度2076.0、直线度0.616、累计爬升48.1、平均坡度0.023、平均最大坡度0.202、陡边0.06；新版BAND默认权重平均长度1285.0、直线度0.986、累计爬升96.6、平均坡度0.075、平均最大坡度0.408、陡边4.75。新版较短较直，合成地形上原始路线更陡。该对照不含真实结构障碍、有效路幅碰撞、最终纵断面修高、施工量、运行时间及内存，也没有统一两种算法的目标函数，不能作为成品优劣结论。日志分别为新版`build/j8-band-grade-1-seed0-15.log`和旧版`../roadweaver/build/j8-legacy-pf-seed0-15.log`。
- 新版仅改变`finslerGradeWeight`的16种子扫描显示，权重1/4/16的平均路径长度为1285.0/1293.2/1325.0，平均坡度为0.075/0.073/0.061，平均最大坡度为0.408/0.381/0.345，平均陡边数为4.75/3.62/0.69。权重16仍有种子出现0.707的最大单边坡度，故只证明参数有响应，不证明达到平缓标准。扫描日志为`build/j8-band-grade-{1,4,16}-seed0-15.log`。
- 新旧原始路线可用`--dump-seed`逐点导出。种子0使用相同合成地形、端点和步长，旧PF输出469站，长度2258.047、直线度0.562、累计绝对高差87；新BAND权重1输出234站，长度1275.457、直线度0.993、累计绝对高差127。该样本仅用于复算路径及评价指标，不能代表多种子或真实施工表现。日志为`build/j8-band-grade-1-seed0-dump.log`和`../roadweaver/build/j8-legacy-pf-seed0-dump.log`。
- `RouteQualityMetrics`的`totalClimb`实际累加每段`abs(ΔY)`，上文称“累计爬升”的数据应读作累计绝对高差。当前共同指标只做同口径后验评价，两种搜索器尚未使用同一搜索目标函数。
- 新增`SharedRouteObjectiveReplay`，从两仓相同格式的原始路径导出中读取指定种子，按新版`FinslerMetric.edgeCost`与相同合成地形计算统一坡度边代价，并同时输出长度、直线度、绝对高差、最大坡度和涉水站数。种子0、坡权重1时，旧PF得2277.225，新BAND得1351.253；旧路469站，新路234站。该评分暂不含结构障碍、路幅及施工约束，也不反映原寻路器的搜索目标，只能说明两条现有路线在该代理代价下的相对分值。证据为`build/verification-j8-shared-objective-legacy-seed0.log`与`build/verification-j8-shared-objective-band-seed0.log`。
- J8/J9本批据此修正`RouteQualityMetrics`的注释，明确指标不参与寻路或施工验收，并标明`totalClimb`为历史字段名；`RuntimeLoadPolicy.heapPressureLaneCap`注释改为当前预检队列保留至少一个通道的行为，不再引用历史68个region与死锁叙述。
- 审计优先注释复核：A1、A9、A10、A11当前实现与说明一致；A3协商发生在`Road`创建前，使用全局桥模式水深阈值的说明准确；A2现注明一阶折算会放宽二阶坡限，回写后仍须正式纵断面验收。
- J9注释A4/A5已将`BasicAStarPathfinder`限定为已删除的旧版实现，并指明当前BAND障碍调用入口；A7的`XXX`占位符已替换为真实静态访问方式。A8移除历史批次TODO，说明`planningSnapshotPresent`只表示作用域已安装、`EMPTY`仍按非空对象计，未改变其判断行为及`ModeDpBridge`日志口径。
- `FinslerMetric`曾把方向代价描述为连续测地线精确解，并称硬禁行只由平滑投影处理。现已按实际八邻接边权传播、硬禁行点/边查询和后续施工验收重写说明，移除过期的线上数值与历史缺陷叙述。权重说明明确坡度平方对上/下坡对称计罚，障碍倍率只改变软代价、不扩张硬净空。
- `ObstacleField`曾将零软势等同完全可通行，并把距离变换误写为接口统一实现。现说明零势只代表不增加软代价，硬禁行由独立查询决定；`ObstaclePotential`则明确只对输入离散掩码提供精确欧氏距离，采样遗漏与硬通行仍由调用方负责。
- J9修正`FrozenProfileDpSolver`重复的文件职责注释，并把参照来源精确到roadweaver-next中间提交`326742d7880660cd829914a68307cd60a16682a8`的`ProfileDpSolver`。算法正文未改，其余Frozen/Reference仍需逐项核对来源和消费入口。
- 粗路径纯平面路段相交和路幅距离算法从`CoarseHeightAwarePlanner`迁入`CoarseRouteGeometry`，两个端点封装为`Segment`后参与粗路径回折、爬坡拼接和局部改线检查，原判定公式保持一致。`withinRoadWidth`原9参数入口已删除，补充严格交叉、共端点及路幅边界测试。维护报告当时为800份生产Java、104718有效行、143个超过8参数的非构造方法。完整离线JUnit 2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-coarse-route-geometry.log`。
- J9来源核对修正`FrozenBridgeSegment`和`FrozenHeightProfileService`注释，确认它们的类正文分别与旧仓对应类92行和116行一致。`FrozenBridgePairIndex`的真实来源锁定为新版提交`8124a9344a71b2292bc1eb22e5c4cd63b040bfe2`，仅作为优化前新版参照。`Road.SpanRange`迁入`RoadSpanProfileOps.SpanRange`，四个生产调用方及测试随之更新，未新增包依赖计数。随后从`Road.tryGenerateRoadCandidate`移除23行未再读取的`segments`、`spans`和`targetY`回写，删除未读取的`featureConfig`字段但保留现有构造器参数。全量回归2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-road-unused-config-field.log`。维护报告现为800份生产Java、104694有效行、143个超过8参数的方法、0份超过800行。
- `Road.tryGenerateRoadCandidate`中的自动路线改良复验抽为`improveAutomaticRoute`，保持候选重建、施工验收、水体与结构验收及拒绝后恢复原走廊的顺序。`FrozenConstructionSpanMasks`的来源说明已精确到`9fa7b6e1b54f9d6a984ad185f0a55aa2edb01563`中的`PathFeature`内联实现。全量离线JUnit 2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-road-quality-stage.log`。维护报告为800份生产Java、104695有效行、143个超过8参数的方法、0份超过800行。
- `FrozenRoadChunkPlanCompiler`原先调用生产`RoadPhysicalReuseNormalizer`，导致冻结编译器与被测代码共享归一逻辑。本批改用独立`FrozenRoadPhysicalReuseNormalizer`，区块边界和指纹仍复用共享工具。现有`RoadChunkDensityRasterTest.culvertKeepsItsConstructionSliceWithoutFillingTheChannel`已覆盖涵洞施工切片。全量离线JUnit 2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-frozen-compiler-isolation.log`，`git diff --check`通过。
- `Road.tryGenerateRoadCandidate`中的初始纵断面阶段迁入`prepareInitialRoadProfile`，集中处理LEGACY/恢复入口、候选快照更新、保护缺口和NETWORK_REUSE跨度补入；保留上游结构裁切、单位站补齐和正式求坡顺序。`RoadUnitStationsTest`继续守住该调用次序及铺面模式传递。JDK 21下完整离线JUnit回归2791项通过，0跳过、0中止、0失败；维护报告为800份生产Java、104710有效行、143个超过8参数方法、0份超过800行。未运行GameTest或隔离服。
- `Road.tryGenerateRoadCandidate`的施工与涉水收尾迁入`prepareRoadForStructureFinalization`，保持施工高度修复、路口合并、跨度一致性、末次修高、最终数据校验与涉水收尾次序。`RoadUnitStationsTest`的AST守卫锁定初始求坡、跨度回写、该阶段与结构定稿的顺序，并检查阶段内修复和验证顺序及求坡模式快照传递。JDK 21下完整离线JUnit回归2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-road-finalization-stage.log`；维护报告为800份生产Java、104722有效行、143个超过8参数方法、0份超过800行，生产有效代码较上批104710行增加12行。主协调方法156物理行，新阶段84物理行，均从方法声明计至结束括号。未运行GameTest或隔离服。
- 用户要求本批代码验证后使用本机凭证同步GitHub。2026-12-10已推送累积提交`d4c8b084`、同步记录`472031b0`、J9粗路径几何拆分`98fdf737`、同步基线`19d4cf9d`及参照整理`8d54d8a3`、`63daf520`。2026-12-11又推送`Road`候选状态清理`7d60d977`与未读取的`featureConfig`字段清理`c842a068`，远端`main`已核对一致。

#### Frozen/Reference 文件名录

下列前16项是被测试消费的冻结参照，后2项只是候选原型，不计入冻结参照数。参照均用于保护新版重构或迁移前行为，不替代对冻结旧仓的独立对照。

| 类型 | 文件路径 |
|---|---|
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/metric/DenseFmmReference.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/metric/FrozenDirectionalCandidate.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/bridge/FrozenBridgePairIndex.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/bridge/FrozenBridgeSegment.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/bridge/FrozenBridgeShareService.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/construction/FrozenConstructionSpanMasks.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/construction/FrozenConstructionTransaction.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/core/FrozenLegacyTargetProfile.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/pathcalc/FrozenHeightProfileService.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/postprocess/LegacyCurveRasterReference.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/postprocess/Round43WidthRasterReference.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/pathlogic/profile/FrozenProfileDpSolver.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/planning/FrozenReadinessCoverageStore.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/worldgen/road/FrozenConstructionStationWork.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/worldgen/road/FrozenRoadChunkPlanCompiler.java` |
| 冻结参照 | `common/src/test/java/net/shiroha233/roadweaver/worldgen/road/FrozenRoadPhysicalReuseNormalizer.java` |
| 候选原型 | `common/src/test/java/net/shiroha233/roadweaver/planning/terrain/CoarseSurfacePreferenceTest.java` |
| 候选原型 | `common/src/test/java/net/shiroha233/roadweaver/metric/DirectionalUpwindCandidate.java` |

- 来源复核：`FrozenBridgeShareService`去注释并归一类名后，与`624110f34539b65f445385f9067a8924263f4d8f`的`BridgeShareService`代码一致；`FrozenConstructionSpanMasks`的73行掩码方法及`xzKey`与提交`9fa7b6e1b54f9d6a984ad185f0a55aa2edb01563`的`PathFeature`内联实现一致，`61eb191d`首次迁出并加入该快照；`FrozenLegacyTargetProfile`仅冻结`apply`方法，其方法体与`44d35834988bc779169ef62c7b6131fede926bf7`的生产实现一致，输入记录和世界回调复用当前生产契约；`Round43WidthRasterReference`整类去注释并归一类名后与`33e95836fcaa36ee3f7fb1cac58bfdeecbf8e5bb`的`PathWidthRasterizer`一致，但共用`SplineHelper.Vec2d`和`distToSegmentSq`。这些新版快照保护迁移或优化，不替代冻结旧仓对照。
- 来源复核续：`FrozenConstructionTransaction`的`execute`正文与提交`4abfd3e0e3b140a01d3b8623262d1ac346a79dea`的`ConstructionChunkTransaction.run`正文一致，计时适配来自`c13b07f`，生产`Access`接口仍共享；`FrozenReadinessCoverageStore`归一类名后与提交`2b4d06e32215d6de6c9d40c2c7421894d1a24be9`的生产类一致。`FrozenRoadChunkPlanCompiler`基线来自`3e2af6afaba609dbbe738a22ce9cdf6b7aec2f8a`并纳入`2a196db`涵洞规则；`FrozenRoadPhysicalReuseNormalizer`同源并纳入`d6246a0`涵洞保护。编译器现调用冻结归一器，区块边界与指纹仍共享`RoadChunkIntersection`、`RoadShardStorage`工具。这些新版快照用于对拍迁移与优化，不代表冻结旧仓兼容性。
- 本轮来源核对修正`FrozenDirectionalCandidate`误标的`44d3583`，归一类名后正文与`DirectionalUpwindCandidate@e680bfb5`逐行一致；`e7de0fe7`随后给生产候选加入局部代价缓存，现有测试逐格核对可达性和到达值，并实际统计代价调用。`DenseFmmReference`最初在`b2e6a0a7`复制`FastMarchingSolver@af5cc72`的布尔数组实现，但`d4c8b084`同时把生产和参照从轴向各向异性Eikonal更新为八邻接边代价传播。因此它现在只验证稠密状态与分页/压缩工作集的一致性，并共享`FinslerMetric`方向边权，不再是`af5cc72`历史算法或独立旧仓算法基线。
- `LegacyCurveRasterReference`来自`2a6fc2d3`的`PathPostProcessor`，只冻结样条生成、中心站抽取和宽度落列；简化、桥掩码、松弛、密化与`SplineHelper`数学辅助仍共享生产实现。`FrozenConstructionStationWork`的控制循环来自`PathFeature@3e2af6a`，快照先归档于`8dc77e52`，再于`1b6433a6`接入`ConstructionStationAccess`。执行版按桥梁结果和隧道端口契约作了适配，测试比较的是站点分批、动作事件、随机消费与失败边界，不覆盖端口背后的生产构件。
- 全仓确认当前不存在站点循环`.java.txt`快照；唯一施工事务文本快照`common/src/test/resources/construction/chunk-transaction-5b399d5.java.txt`由`ConstructionBudgetWiringTest`读取，属于有效AST夹具。
- `FrozenBridgeSegment`复制自提交`3e2af6afaba609dbbe738a22ce9cdf6b7aec2f8a`的生产类。类名和可见性归一后，与旧仓冻结提交`2c6547a683f6219a5b7c9c4d9f871a77cf3751e0`中的`BridgeSegment`正文92行逐行一致，由`BridgeSegmentIndexTest`消费。该对照不覆盖外部依赖。
- `FrozenHeightProfileService`复制自提交`8ed6c1f0789f73190278736d90c0968a06bfbfc5`的生产类。类名和可见性归一后，与旧仓`HeightProfileService`正文116行逐行一致，由`HeightProfileWindowTest`及`StableHeightWindowTest`消费。外部世界读取、配置及几何依赖不在本类逐行对照范围内。
- `FrozenBridgePairIndex`复制自提交`8124a9344a71b2292bc1eb22e5c4cd63b040bfe2`的生产`BridgePairIndex`，类名归一后99行逐行一致，由`BridgePairIndexTest`消费，不代表旧仓兼容性。其余来源定位和逐段对应仍按J9复核。
- 冻结编译器独立性修复于2026-12-11以`de016afa`推送，`HEAD`与`origin/main`同为`de016afa103f1ad97a628206b38d701b8e8e272e`。最近全量离线JUnit回归2791项通过，日志为`build/verification-j9-frozen-compiler-isolation.log`；隔离服、GameTest和服务器仍保持暂停。
- 基准仅测原始中心线，不将“路宽1”或整幅净空计入约束。隔离服、GameTest及真实服务器均未启动。当前最近一次全量离线回归为2791项通过，0跳过、0中止、0失败，日志为`build/verification-j9-frozen-compiler-isolation.log`。J4/J5此前记载的2785项属于上一批套件计数。

### 联合复核中的判断更正与证据边界

- 修复前EXP-1复跑得到45度斜坡的爬坡/等高线到达代价比0.998793，方向评价比为1.945，模型差异成立。修复前EXP-2在默认权重1时回溯最大偏离39.6格，平地五端点探针最大偏离21.35格，弹性带后对应18.7格。真实种子成路率仍接R7。
- AG的EXP-4在同地形上更换了搜索策略、坡罚函数和水体倍率，其“旧PF等价”也是手写近似模型。该实验说明路线有改善空间，算法优劣、参数贡献与正式旧版性能需要J8同口径验证。单轮耗时及4.8倍比例仅保留原实验上下文。
- 默认LEGACY确实跳过整幅自侵检查。另一个报告的当前字节码对照使用0.9.284占地快照和历史日志，0.9.312原始失败快照已缺失。E17/E18/1056不能统一登记为当前完整生成链已重放验证。
- REPRO-5未翻转不能作为F-15生产链仍故障的证据。当前SnapshotOrchestrator与PlanningSnapshotPreparation传入真实起点解析Future，TaskFutures按已传入的独占阶段传播取消。后续仅对实际调用链发现的取消缺口立修复项。
- FastMarchingSolver热循环已调用ComputeService.checkpoint，后者进入ThreadPoolManager.throttleSearch，局部及粗地形搜索也已有让渡入口。R3-11中“缺少旧ThrottleHelper功能”的笼统判断更正为按具体热循环与测量核对。
- F-03已在生产者将裁切后的单站CULVERT转换为ROAD_CROSSING。校验器拒绝不合法的单站物理跨度符合当前契约。其它生产者是否产出非法跨度按具体入口核对。合法单站TUNNEL被规范化删除另按J1修复。
- 报告建议的DP默认切换、包循环降至12对、固定百分比性能收益及新增缓存或统一策略类型，均作为设计建议评估。现阶段先落实能解释失败的源码修正，各项性能与行为目标根据同输入基准确定。

### R1现有算法与约束审查入口

- 路网拓扑从NetworkPlannerFactory进入PipelinePlanner，使用粗地形度量、测地距离和Kruskal最小生成森林。核对拓扑选边近似与单路真实可施工条件，以及失败边的补边、重试和连通恢复。
- 单路从RawPathSearch进入PathfinderFactory、BandPathfinder、BandRouteSolver，调用FastMarchingSolver、ArrivalTimeField和ElasticBandSolver。当前工厂统一创建BandPathfinder，历史算法名和模式名需要结合实际消费者解释。
- 高程默认进入LEGACY连续求坡，RoadGradePlanner内部也使用局部动态规划。ProfileSolverMode.DP由显式属性选择。核对实际两条链的边界和共享规则。
- 后续包含桥涵隧角色、高程修复、样条加密、借道接坡与施工落块。核对各阶段修改XZ、Y、站序和跨度后，后续使用的约束及快照是否同步。
- 重点分析粗网格与端点接边、搜索外扩、窄通道、方向代价、单位换算、平滑后的完整路幅、固定高程和桥隧净空。区分实际无解、搜索未覆盖、预算耗尽、取消和采样失败，检查造成误拒的条件及已有恢复是否生效。
- `FastMarchingSolver`保留兼容入口名，当前以方向代价一致的八邻域最短路传播计算到达场；`ArrivalTimeField`按同一边权回溯。Finsler方向二次型及禁行边缓存已接入生产，连续坡罚和权重对照仍按J8核验。

### R3混合算法分析范围

- 候选一为现有测地拓扑、FMM、弹性带与求坡流程，分析其代价及约束一致性和已有局修能力。
- 候选二为分层或多分辨率全局搜索结合局部精细搜索，分析粗层漏通道、细层接边与按需采样成本。HPA*作为分层思想参考，评估世界及保护快照变化时的预计算与失效成本。
- 候选三为局部A*、Theta*或Lazy Theta*结合现有求坡与平滑，分析路段方向、完整路幅碰撞、非均匀地形代价、桥隧模式和坡限如何进入搜索。Lazy Theta*原论文以欧氏线段长度和可见性为模型，本项目的施工代价需要单独核对。
- 其余算法按图搜索、采样规划、局部控制、优化及学习等家族评估。缩写含义不明的变体先追溯原论文，逐项给出适用条件、代价和是否值得进一步比较的依据。
- 两份独立分析已交付，具体选择见J1至J9。方案A所代表的方向一致寻路与受约束平滑作为主方向，按需吸收局部细分辨率和受限LOS。传播和回溯实现随确定的代价模型推导，默认求坡模式的取舍另由同输入行为决定。隔离服继续暂停。

### R6已定位的剩余注释示例

- BandPathfinder已按唯一生产实现及实际消费者重写职责说明，移除“第5个实现”和“AB开关真正生效”的错误描述。
- PipelinePlanner已修1500×1500区域的采样算术，并将采样步长注释附着到实际常量。`FastMarchingSolver`当前使用八邻域方向边权传播，方向代价从端点缓存读取，回溯复用同一边权。

### R7实机待办

| 范围 | 待确认内容 |
| --- | --- |
| 实际整路 | E17、E1、E18、1056及岩浆线的首个实际断点、坡道、完整路幅、桥头、洞口与保护缺口。分别记录规划、落盘、分块施工和整路通行结果。 |
| 新旧同输入 | 保留统一16路同种子对照，比较连通率、坡度、工程量、摆动及多余折返，核对极端山地折返和共列情况。 |
| 客户端与旧档 | 正式混淆包、手绘恢复、H地图、多存档隔离、跨块倒序、重复补建和真实旧档重进。 |
| 实卡与关联模组 | 真实GPU校验与并发，河流、长城、巨树保护等组合及既有缺少相关模组的场景。 |
| 性能 | 同起点记录开局、采样、拓扑、走线、求坡、合并、补建、内存与完整tick，注明输入规模和真实采样成本。 |

## e23a1f4c全仓独立审查执行记录与待办

本节为2026年12月8日新增待办，来源为Antigravity的0.9.321全仓独立审查报告，审查代码基线为e23a1f4c。报告原件位于C:/Users/18364/.gemini/antigravity/brain/33741255-ff97-461c-8544-ffc97c8594f8/roadweaver-next-09321-audit-report.md。

本节保存较早审查的执行记录。T1至T4的代码工作已随各批完成，第二份审查的逐项结论、最新本地验证及当前T5状态见本文开头。

下文A至E批及0.9.320、0.9.321记录说明此前实现与验证范围。本节跟踪新报告指出的剩余边界，历史通过记录保留原有适用范围。

### 执行边界

- 目标继续为平缓、连续、能实际通行的道路。每批同步修复功能、减少重复决策、调整必要文件归属并修正对应中文注释。
- 核实精采OpenCL子系统的生产、关联模组、反射及资源引用，删除不可达实现与未使用内核，并清理启动加载、缓存、专用测试和契约记录。
- 核实AutomaticPlanningSampling链没有生产活动来源后，整体移除状态、网络包、客户端缓存及渲染分支，并同步契约记录。
- 独立API公开接口暂按兼容保留，补齐真实语义与消费边界。关联仓零引用只作为调查依据，公开接口下线另行决定。
- 每份项目自有维护代码文件最多1000行有效代码，覆盖生产、测试、GameTest、OpenCL和脚本。注释及空行不计，导入和声明计入，使用支持相应语言字符串的词法统计。职责混杂、方法过长和参数过多的文件即使未超限也应审查拆分。
- 隔离服继续暂停。代码阶段执行必要的离线回归、GameTest、编译构建与契约检查，整路与客户端实机项目保留至T5。

### 按依赖推进的任务

| 编号 | 任务与报告来源 | 本批交付范围 | 完成条件 | 当前状态 |
| --- | --- | --- | --- | --- |
| T1.1 | 隧道预检与延迟施工。A-01、C-01、D-03。 | 核对完整断面预检和区块边界入口，传播Deferred与取消，修正加载失败、无效几何的连续性放行。核实后删除被TunnelStationRoles取代的旧洞口判定与重复计数。 | 缺邻列时按真实施工入口延后，恢复后可重放。覆土不足、硬保护、流体和高度越界分别按实际契约处理。 | 代码与本地验证完成 |
| T1.2 | 孤立端挂接与旧档主路快照。A-02、A-04。 | 修正ExistingRoadAttachment端点选择，保留待接入的原端点。收拢快照等待记录的世界归属、淘汰与清理，核对旧档无所有者道路的实际兼容入口。 | 正反向单端孤立、双孤立和双端已接入均有实际选点覆盖。快照淘汰、丢弃及同JVM重进后可真实重建，主路校验使用对应连接。 | 代码与本地验证完成，真实旧档降洞待T5 |
| T1.3 | GPU粗采首次校验、取消及并发。A-03、A-11、A-12。 | 保证首次校验异常后释放等待者，取消不永久禁用GPU。核对各通道资源所有权后缩小共享锁。取消不交付半计算瓦片，清理区域采样吞异常、finally返回及在飞表可见性问题。 | 可控并发反例覆盖校验失败、等待取消和后续请求恢复。确认各通道资源独立，未完成瓦片不写盘。 | 代码与本地验证完成，实卡并发性能待T5 |
| T2.1 | 开局规划、拓扑与提交状态。A-05、A-06、A-13、A-18、C-08、A-23部分。 | 对齐FILTERED与就绪判定，取消和纪元失效不伪装为空成功。修正局修覆盖借道成功、路边内容提前写盘、反向路径取错端点及二维身份混用。核查ElasticBandSolver中点推障和局修预取步长。 | 真正空拓扑能收尾，取消不写完成。连接状态对应实际入库道路。候选淘汰不遗留路边内容，非零Y及反向缓存结果正确。 | 代码与本地验证完成，缺归属元数据的旧档按T5复核 |
| T2.2 | 执行器、结构准备与生命周期。A-10、A-17、A-19、A-22、A-23部分。 | 核查显式调容去抖、停服顺序、走廊许可释放、预备任务取消、跨世界圆盘缓存、私建线程池、结构预测跨块验证和村庄归属聚合。补齐求解热循环的取消响应。 | 显式调容即时生效，取消不泄漏许可，在途任务停止后释放状态。结构与高度缓存按真实世界生命周期清理。 | 代码与本地验证完成，共享候选发布已在T4补齐 |
| T3.1 | 求坡、施工修复、桥涵与隧道几何。A-07、A-08、A-09、A-20、A-23、C-04至C-07、C-09。 | 处理修复结果为空及重复reconcile，核对DP恢复是否丢弃可施工剖面。修正斜桥导致整路接坡放弃、结构绕行后数据与快照错配、坡限开关及侧填支持边界。统一桥墩区块归属、桥面投影、涵洞锁定和洞顶净空。 | 端点与桥头接坡反例通过，修复后有效高程得到保留。计划体积与实际施工一致，配置语义贯穿实际入口。 | 代码与本地验证完成，对应配置及注释已在T4补齐 |
| T3.2 | 借道、并排合并、运行期及持久化。A-14、A-15、A-16、A-21、C-02、C-03、D-05、A-23部分。 | 核查反向拼接、并排候选排序、坐标编码错配、邻站搜索范围、主次路原子提交、多跳借道、边界台阶和裁切锚点。修正闲时取消、补建、多玩家归属、删路撤账、短暂IO误判损坏、复用回退残留及缓存锁内IO。 | 最终保留次路能接到实际承担施工的主路。状态、存储与补建一致。删路重加及并发取消可恢复，普通IO失败保留可重试数据。 | 代码与本地验证完成，运行期回传及取消清理已在T4补齐 |
| T4.1 | 超千行内核与精采OpenCL死子系统。第四节、D-02。 | 核实后删除不可达精采实现及内核，按密度计算与粗采内核职责组织剩余源码，调整资源加载及契约摘要。 | 全部维护代码文件有效代码不超过1000行，粗采入口正常。记录真实删除量、资源变化和兼容边界。 | 代码与本地验证完成，全语言规模检查已接正式入口 |
| T4.2 | 地图、手绘与客户端归属。B-01、A-22、D-01、D-06。 | 清理AutomaticPlanningSampling死链。拆开地图网络的服务端与客户端实现，共享DTO归入公共包，手绘编辑器归入client。核对快捷键、地图标记刷新、手绘修订号、跨档清理、混淆敏感植被判断及跨模组超时取消。 | 服务端业务与共享数据摆脱客户端UI依赖。实际使用的地图、手绘和跨模组入口保留所需行为，客户端实机部分明确转入T5。 | 代码与本地验证完成，客户端实机归T5 |
| T4.3 | 共用模型、死代码、词表、守卫与文档。B-02至B-05、C-10至C-12、D-04、D-07、E-03至E-05。 | 区分并收敛坐标键与跨度索引，整理基础模型、文件IO、求解适配和存储变化通知的归属。清理无消费者实验链、测试夹具及失效探针，重写反编译词表并减少重复读盘。修正架构守卫范围、陈旧基线、路径错误、重复自测、乱码和测试数硬编码。补完仅扫描文件的语义审查。 | 真实依赖减少，守卫覆盖common、fabric及维护内核。测试验证实际契约，中文注释与实现相符，任务和交接反映实际证据。 | 已记录批次代码与本地验证完成，注释语义继续按文件复核 |
| T5 | 整路、性能、客户端与整包实机确认。原F1至F4、Q5及新报告E类。 | 用户恢复隔离服后检查E17、E1、E18、1056及岩浆线，继续同种子16路对拍、分阶段性能、手绘地图、旧档、多存档及关联模组组合。 | 按实际冻结成品记录首个断点、坡道、桥头、洞口、整路通行与耗时。明确代码验证和实机覆盖范围。 | 实机待确认，隔离服暂停 |

T1优先处理，其中独立的小修可提前交付。T2至T4中的文件拆分和注释修订随对应功能修改完成，T4承担剩余跨包整理与全量复查。报告中的建议类名及目录作为设计输入，落地时以实际责任、调用关系和现有类型为依据。

### T1执行记录

- T1.1移除薄覆土提前退出后强制放行的分支，定稿角色继续决定断面，完整预检流体及保护。缺列沿Deferred延后，取消和读取异常向施工事务传播。删除旧洞口段长算法、恒假角色判断和重复计数，现行角色测试改为TunnelStationRolesTest。
- T1.2挂接保留原孤立端，双端可接入时选择较短的有效接入段，受保护缺口及自身借道站不充当物理锚点。删除独立的已完成快照Future缓存，直接使用真实走廊快照的增量覆盖复用。主路校验显式传入还原连接，兼容缺少所有者的旧道路。
- T1.3把首次会话校验收拢到OpenCLSessionValidation，采样或校验失败均释放等待者，后续可重试。设备等待中断沿取消传播，保留各设备通道自身提交闸门，移除跨通道整次采样锁。瓦片及区域取消不交付半结果，取消剩余并行请求。
- 本地验证为2578项离线回归、90项GameTest、Fabric测试及构建通过，日志build/verification-t1.log。新增GameTest通过实际refreshPlanningSnapshot入口证明相同路径快照被丢弃后可重建，既有缺邻块等待与重放GameTest继续通过。
- 生产Java有效代码从110672行降至110428行，净减244行，纯注释净减86行。统计为build/source-metrics-t1.tsv。依赖变化来自复用TaskFailures、挂接物理跨度掩码和施工Deferred，已按真实解析结果更新基线。
- 本批为开发提交，历史0.9.321发布证据及冻结件继续作为此前交付记录。build/libs中的同名JAR已由本批构建生成，后续统一发布时更新版本与冻结摘要。GPU实卡吞吐、真实旧档主洞及整路通行继续归T5。

### T2第一批执行记录

- FILTERED及其他终态不再要求规划草稿。规划与局修的纪元失效、中断和取消沿实际异步入口传播，开局失败不写完成检查点。局修失败结果不覆盖先前成功的借道结果，最终连接状态以实际入库的直达或接入分支为准。
- 开局路边内容在道路正式接纳后准备，被淘汰候选不提前写盘或标记走廊。开局候选保留路径缓存，运行期正式提交后再丢弃。InitialRouteBatch持有本批状态，协调器拆出首轮和局修阶段，跨类调用显式标出归属，修正逐路检查点等同道路落盘的旧注释。
- 未知端点按缓存路径的实际邻近端采样。连通分量、候补占用和自动追加拓扑使用二维身份，自动追加不会复制非零Y的待建边。存储及手绘路径的三维身份继续保留，新增反例覆盖不同高程的手绘连接共存。该反例用旧ConnectionTopologyReconciler执行时失败，修复后通过，证据build/verification-t2-negative-topology.log。
- 显式线程调容立即生效，只有负载自适应使用三秒稳定窗。走廊准备用CorridorSnapshotQueue异步排队，取消释放当前名额，不再用公共线程阻塞等信号量。修坡工作池接入ThreadPoolManager纪元、排队任务取消和停服回收，首次使用时确定自动容量。
- 移除独立的圆窗Future缓存，直接复用真实世界快照的覆盖范围。未知端点注册表按ServerLevel隔离，维度清理只移除对应注册表。停服先停线程池再清缓存，非主世界卸载不清空主世界运行期桥状态，预备批次失败或取消会撤销剩余批次并结束进度。
- 村庄归属聚合整个准备窗口的部件盒。结构验证从locatePos还原实际起点区块，覆盖正负坐标和跨块偏移。弹性带检查相邻站之间的受阻线段，FMM和两类DP求解热循环接入中断响应，局修预取使用本轮步长。
- 本地验证为2598项离线回归、90项GameTest、Fabric测试及构建通过，跳过、中止和失败均为零，日志build/verification-t2.log。生产Java有效代码110428至110620行，本批净增192行，纯注释净减76行，统计build/source-metrics-t2.tsv。新增代码用于实际队列与世界归属，同时删除旧信号量等待、跨世界Future表和私建修坡池。
- 尚待继续处理的跨批边界包括未知端点候选在最终接纳前影响共享高度、旧连接缺少手绘归属时的自动去重，以及静态路边内容表的世界归属。不能据二维拓扑修复全量压平存量连接。Road的单路收尾拆分和剩余通配静态导入随T3及T4继续处理。

### T3.1第一批执行记录

- LEGACY施工修复直接交回已修复候选，路口合并后统一执行一次reconcile，去掉重复协调及其空引用出口。合并后的DP修复同样进入resettle，重算及换口无解时，原候选实际可施工且最终几何有效则保留原候选。
- 末次锁高闭合区分桥内连续边与普通引道，斜桥固定高程不再使整路接坡提前退出。侧向支撑上界贯穿普通剖面平滑，平滑不能把已压低的边坡站重新抬进超填区。山体候选和桥隧DP观测读取坡限开关。
- RoadWaterFinalizer接管水域碰撞、短跨、涵洞和绕水收尾，Road主流程缩短。结构绕行重新检查最终几何，失败候选改变过快照后恢复交付道路的实际走廊。
- BridgeCrossSection统一程序桥施工和体积计划的真实法向投影，使用相对坐标避免大坐标定点投影溢出。宽桥墩按列分配到所属区块，无甲板的邻块仍可补其桥墩列。模板桥与程序桥的pierMaxHeight统一为0关闭，配置元数据、中英文界面解释同步更新。程序桥照明使用实际灯距配置。
- 涵洞锁住NETWORK_REUSE、JUNCTION_ANCHOR和TUNNEL_JUNCTION。全幅最大水深与最高水面分别聚合，避免深列掩盖另一列更高的水面。水下隧道校验包含净空上方实体顶板，角色缓存包含顶板高度，体积计划的断面、玻璃壳和封水使用调用方配置快照。
- 本批2611项完整离线回归通过，跳过、中止、失败均为零，日志build/verification-t3.log。新增净空变化角色回归随后定向通过，日志build/verification-t3-role-focused.log。91项GameTest、Fabric测试和构建通过，日志build/verification-t3-gametest.log，其中新增真实跨块宽墩施工证明中心块不越界写入，邻块随后补齐全部支撑列。
- GameTest首轮新增夹具缺少BridgeSegment而中止，补齐生产上下文所需几何后重跑全部91项通过。原有源码顺序守卫按真实新增桥墩派发规则调整，水域证据守卫跟随拆分后的实际调用入口，配置菜单一致性测试同步核实新版说明。
- 生产Java有效代码110620至110696行，本批净增76行，统计build/source-metrics-t3.tsv。后续继续复核默认配置下的普通接坡、候选共享高度、运行期借道及持久化。关闭全局坡限时，涵洞仍保留可步行的相邻站几何约束，此项按实际调用契约继续核对，不能直接把其数值改成无限高差。

### T3.2第一批执行记录

- 反向共用走廊按次路行进方向拼接。完全重合的接缝保留一个主路站，借道范围按实际拼接下标计算。较长的非并排段不再掩盖另一段真实并排，元数据去重统一比较二维坐标，邻站查询覆盖实际拆分半径。
- 借道依赖要求每个共用站都由真实物理路面支撑，主路的借道段不能冒充实体路面。接缝同时约束借道站与相邻普通站，避免两侧各差一格合成两格台阶。头部裁切保留最后一个接入站和接驳锚点，普通端点接驳不再误入洞口降坡分支。
- StoredRoadJunctionCoordinator接管存量道路的世界读取、校验与提交。主次路都按预期旧版本核对，在同一存储事务内发布，成功提交后才更新后续选主和地图结果。旧档无所有者道路从实际端点重建连接。
- 空闲生成复用完整生成结果并接入补建收尾，取消沿取消退出且释放在途归属。玩家窗口按并集保留待建道路，避免一位玩家驱逐另一位玩家覆盖的道路。失败的近路接入保留原规划路径。
- 删除道路同步撤销其施工账本。清理目录成功后复位只读降级状态，未删净目录则保留当前内存视图。路径和路边待办的普通读取失败保留文件，确认解析损坏后才隔离。路边待办内存及去重按世界保存，落盘成功后才发布新增或注入标记，写入失败可以重试。
- PlannedPathCache移除ConcurrentHashMap桶锁内IO，同一路径的磁盘操作使用按需释放的独立锁。过时写入不能覆盖新发布，执行器拒绝提交会归还待写计数。穿村回退在正式接受前不发布共享借道记录。
- 2630项离线回归、91项GameTest、Fabric测试和构建通过，跳过、中止、失败均为零，日志build/verification-t3b-final.log。定向对照修改前实现的21项检查中，7项反例失败，日志build/verification-t3b-negative.log。生产Java有效代码110696至110775行，净增79行，统计build/source-metrics-t3b.tsv。
- 后续继续检查候选共享端点高度的接纳时机、运行期撤销与回调顺序、存量自动连接归属及共享状态写回的重复代码。当前源码已修复多人窗口选择和穿村复用回退，真实多人调度及完整穿村路线仍需结合实际世界入口验证。

### T4.1及T4.2第一批执行记录

- 确认精确高度工厂固定返回CPU，精采OpenCL九类没有生产活动来源，关联仓同名实现属于各自包且未引用本仓类型。移除九类、七个精采内核及启动加载、维度缓存清理，继续清理多根密度图、节点用途掩码和未消费的插值设备缓冲。粗采Java和内核节点布局同步由六整数改为五整数。
- OpenCL源码按噪声计算、密度图求值和粗高度入口拆为OpenCLNoise、OpenCLDensityGraph、OpenCLCoarseHeightKernel，有效代码分别374、313、69行。运行时按依赖顺序装配，驱动不依赖磁盘include。噪声和粗高度数学正文词法对照保持一致。本机RTX4060完成真实内核编译及入口创建，三类密度图12列结果与CPU对照相同，日志build/verification-t4a-native-kernel.log。
- 删除AutomaticPlanningSampling活动表、范围、私有协议、客户端缓存及渲染链。继续移除失去最后消费方的MapSamplingOverlayRenderer及其范围和快照模型。原地图状态栏的采样会话信息保留。
- MapSnapshot、MapSnapshotPatch、MapLoadPhase、MapRequestRect及四个服务端收集器迁入map.snapshot。客户端网络接收和请求发送移至client.network.fabric。手绘编辑器及Fabric平台实现迁入client.route.editor，共享模型和服务端收集不再读取客户端会话。连接端点在客户端合成，显示开关即时筛选且保留连接线。
- 补齐TOGGLE_HUD和ABORT_PRELOAD正式注册。手绘施工只在服务端提交，编辑状态、撤销栈和完成结果回到原世界客户端线程结算，路线载入更新修订号。端点按钮直接使当前屏筛选结果失效，关闭地图不会回写过时显示状态。
- 原版植被按真实类型识别专用树木、柱状植物和紫颂，第三方名称识别使用Locale.ROOT。1.21.1的仙人掌经BlockColumnFeature生成，审查建议中的CactusFeature类在此版本不存在，按实际映射改用柱状植物入口。
- 未知端点预协商仍按世界保存，移除单个候选对后续高度的永久下调和未使用的地形、坡限参数。新增反例证明较低试算不会压低下一候选。
- UI守卫由文件数量下限改为真实入口检查，原有按钮、快捷键和配置绑定检查保留。网络契约记录迁移后的客户端入口和已下线私有包，新增拆分内核资源摘要，接口契约未下线。
- 2635项离线回归、91项GameTest、Fabric测试和构建通过，日志build/verification-t4ab-final.log。5项Python契约测试、21项证据测试及25份API、82份旧资源加2份新增资源检查通过。生产Java有效代码110775至108417行，净减2358行，统计build/source-metrics-t4ab.tsv。全部维护Java词法统计最大为979行，其他语言继续检查。
- 尚未完成的代码包括手绘跨档附属状态清理、Streams严格预热与取消、API自动接线标志、本地化反编译变量及重复读盘、剩余死入口与注释语义整理。客户端操作、真实整路和完整GPU性能仍按T5范围执行。

### T4.2补充及T4.3本地化执行记录

- 中文名称逻辑去掉反编译变量、原始Entry强转和纯查询外围的Throwable兜底。48项模组、57项精确结构、206项短语、558项单词从Java常量迁为独立资源，资源加载统一为一次解析、不可变映射。原有结构名称资源从四次重复读取改为一次，精确名称、短语、逐词及特殊村庄路径的优先级保留。
- 对照修改前实现的22386项公开名称查询输出，覆盖空值、未知名称、全部资源键和词典组合，输出完全一致，证据build/localization-before.jsonl、build/localization-after.jsonl。该对照说明查询行为保持，未把程序不再捕获致命错误描述为相同行为。
- 手绘会话切档清除提交计数、最近摘要、待回传结果、移动撤销节流与自动保存状态。严格河流预热超时不再当作已完成，普通预热仍可继续地形识别，取消和致命错误在占用一次性故障日志名额前传播。删除对常量超时取值的无效Throwable兜底。
- API的autoConnect=true采用连接到水平距离最近已有端点的策略，false只登记结构。通过真实世界数据门面的GameTest覆盖开关与最近端点选择，不立即启动道路生成。
- 修正build.gradle四处损坏的中文注释及三个package-info文件头格式。2641项离线回归通过，日志build/verification-t4c-final.log。API新增GameTest初轮误要求存储保留连接方向，改为核对无向拓扑后，全部92项GameTest、Fabric测试及构建通过，日志build/verification-t4c-gametest.log。
- 26项Python测试及独立API、资源契约通过，新增词典纳入资源摘要。生产Java有效代码108417至107436行，净减981行，统计build/source-metrics-t4c.tsv。继续收拢实验链、无用旧入口、基础类型归属、架构守卫及注释语义，尚未结束T4。

### T4.3基础归属、实验链及守卫执行记录

- PlannedPathKey归入core.model，FileStorageIO归入util，PathFeature归入worldgen.road，ClientNetBridge及Fabric实现归入client.network。求解适配包更名为solverbridge，避开实际桥梁包。外部河流模组按包名前缀识别的RoadWeaverPathFeature保持原包。
- AvoidanceObstacleField、RoadNetworkPlan、AbRunner及整网离线求解归测试源集。正式RoadPipeline保留真实拓扑入口，离线流程复用该入口。删除同源AB影子包装，三种历史模式标签继续兼容当前单个Band求解器。修正测试夹具step大于1时软场索引错误。
- 删除无生产消费者的旧开局提交、整网吸附和关闭的拓扑候补链，继续删除失去唯一消费者的SpawnConnectivityValidator。scheduleCoordinatedRegion经tick调用仍然活跃，报告D-05对该方法的删除建议排除。
- 粗路径和精确路径入口不再把取消当作普通失败继续回退。既有道路挂接查询传播取消，手绘在查询替代端点前按真实归属分流，保留玩家预置路线。
- 架构扫描纳入Fabric，双向关系合并普通导入与全限定名。规模与客户端依赖白名单按实际精确收紧，文件规模改用共用JDK21词法器，覆盖生产、测试、GameTest和维护Java工具。守卫登记只要求真实测试类，辅助统计类通过其调用测试覆盖。
- common:test只调用一次完整套件，删除29个重复JavaExec依赖和已失效的客户端源码exclude。独立调试任务保留。源码统计工具与清单脚本共用同一词法实现，注释、文本块和孤立回车有反例覆盖。
- 2640项离线回归、92项GameTest、Fabric测试及构建通过，日志build/verification-t4d-final.log。测试数减少来自删除两个死AB包装测试、合并重复规模检查及新增实际取消、词法反例。26项Python检查和独立API资源契约通过，日志build/verification-t4d-parity.log、build/verification-t4d-evidence.log、build/verification-t4d-contract.log。
- 生产Java有效代码107436至106627行，净减809行，统计build/source-metrics-t4d.tsv。1257份维护代码的全语言词法清单无超过1000行文件，最大Java为979行，证据build/verification-t4d-sizes.log。Java使用JDK词法器，OpenCL和脚本用本机语言词法器另行统计，完整多语言自动入口继续补齐。
- 剩余T4代码继续处理最终施工修复的统一结果校验、坐标键布局与旧存档兼容、存储变化通知、无调用小方法、跨类通配导入、中文注释语义及验证脚本漏跑入口。隔离服继续暂停。

### T4.3施工修复、坐标兼容及调用归属执行记录

- ConstructionHeightRepairer从RoadPathCalculator拆出施工高度协调，保留可施工原剖面，改线结果先整理最终几何再按同一几何及挖填条件接纳。无法重建或原剖面未改变时，不再把原本未通过的道路当成功结果交回。两项新增GameTest经真实repairFinalHeightConflict入口检查缺目标高度和缺铺面原路，原有高山整格坡保留测试继续通过。
- CoordKeys集中二维列和原版区块键，20处私有重复实现或兼容入口改用公共编码。PendingStructureStorage内存统一原版区块键，文件边界显式转换为历史X高位文件名。负坐标和整数边界测试通过，真实文件门面覆盖旧待办读取、追加、清缓存重载及注入删除。
- 存储变化改经平台初始化注册的监听端口通知施工调度，移除persistence对generation的反向依赖。changed与reopened共同唤醒待办，只有重开施工而占地不变也会解除旧空块标记。
- 82份生产文件的1328处跨类调用或静态状态显式标出所属类，前后29796处静态方法与字段绑定一致，日志build/verification-t4e-static-binding.log。清理93项无用显式导入，代码词法对照不变。对应源码守卫更新实际类型和文件路径，方法清单用Java语法解析，删除误将方法调用登记为声明的旧条目。
- 删除仅测试维持的Readiness/decideReadiness、无消费pendingCount和removeRoute、恒假GPU分流及无用常量。预加载回归直接穷举生产Snapshot.isSettled。两类配置子页入口共用OpenScreenEntry。528历史存档重放归scripts/benchmarks独立探针，需显式指定存档，缺数据报失败，常规自测出现跳过也直接失败。
- 验证脚本补上fabric:test和compileGametestJava，按真实测试登记及非空完整摘要判成功，移除过时测试数下界。18项成功门控、3项重试模拟通过。配置故障注入脚本修正旧包路径、已删除菜单路径及固定35项假设，实际负控执行随干净提交后继续。
- 修正模式DP已进入生产、模式观测仅一阶坡限、平台入口、结构阶段和施工修复日志等中文说明，清除相关版本流水账及断链。普通观测失败只记统计，取消和致命错误继续传播。Java注释扫描先用夹具证明能识别英文说明并排除字符串数据，再扫描全部维护Java，未发现需翻译的纯英文说明。
- 2647项离线回归通过，日志build/verification-t4e-final.log。GameTest首轮在既有悬空岩层夹具的连续山体断言失败，补齐山顶以上列清理和实际高程诊断后，全部94项GameTest、Fabric测试与构建通过，日志build/verification-t4e-gametest.log。夹具原山顶断言保留，未把首次失败算通过。
- 生产Java有效代码106627至106379行，净减248行，统计build/source-metrics-t4e.tsv。当前1262份维护代码均未超过1000行，Java最大979行。剩余运行期状态写回、候选搜索职责、全语言自动检查及非关键类注释语义继续复核，隔离服仍暂停。

### T4.3职责拆分、手绘归属与运行期回传执行记录

- CoarseTerrainProfilePlanner承接粗地形剖面预检，CoarseRouteChoices独立为候选集合文件。LandTunnelSpanExtractor承接陆地山体包络、全幅覆土与诊断，PathSpanExtractor保留公共水陆跨度编排。ProfileCandidateGeometry集中局部候选几何，ConstructionHeightRepairer将局部改线与剖面恢复拆成独立步骤。
- RuntimeConnectionUpdates归并运行期和闲时的状态写回及主线程接纳，原连接不存在或状态已改变时拒绝迟到结果。原连接的手绘对象在状态发布前取得，接纳后补建使用同一对象。普通运行期改走已有完整生成入口，失败可尝试挂接附近旧路，手绘保留其指定路径。
- 生成与挂接重试共同持有原请求的取消身份，嵌套TaskScope不能覆盖它。旧纪元、删除和未接纳结果清理其持久化道路，Road在发布后异常或取消时也经finally撤销。存储锁内核对期望道路内容，取消旧结果不删除已被其他任务更新的同指纹剖面。已完成连接使用的道路在重复请求撤销时保留。
- 自动拓扑入口读取已持久接纳的手绘三维边，登记尚未重建时也保留它。自动重叠裁切按二维身份替换，同时排除已接纳手绘连接。完全没有手绘归属记录的更旧数据仍无法仅凭非零Y可靠区分，保留真实旧档复核范围。
- 移除仅测试维系的LoadSignalBridge辅助入口与两个GPU死计数，测试转走实际RuntimeSignals入口。修订山体诊断、运行期发布、节流、自测聚合与守卫前提的中文注释，去掉过时版本故事并纠正JUnit中止被描述为通过的错误。
- check_source_sizes.py接入verify.ps1，使用JDK词法器、Python正式分词与PowerShell正式解析器统计各语言，字符串中的注释标记保留。1274份维护代码均不超过1000行，最大979行，日志build/verification-t4f-all-sizes.log。全量Java英文独立注释扫描为零，build/english-comments-t4f.jsonl；此结果不等同全仓注释语义逐条审查完成。
- 2650项离线回归、100项GameTest、Fabric测试及构建通过，跳过、中止和失败为零，日志build/verification-t4f-complete.log。新增真实Fabric测试覆盖迟到回传、原请求取消、旧纪元撤销与已完成连接保留。26项Python检查、25份独立API及82份旧资源契约通过，18项验证入口与3项重试检查通过。实际verify.ps1入口全绿，日志build/verification-t4f-entry.log。
- 生产Java有效代码106379至106385行，本批净增6行，纯注释18310至18217行，净减93行，统计build/source-metrics-t4f.tsv。累计相对本次独立审核基线110672行净减4287行。当前为开发构建，未更新历史发布摘要。客户端配置、装饰与剩余注释继续复查，隔离服暂停。

### T4.3河流误拒、客户端与注释语义执行记录

- 河流修复原预检只按矩形边缘湿段数判断整个窗口无解，两段互不相连的边缘河道也会误拒中央旱岸旁路。移除该预检、配置字段、菜单及语言键，局部搜索继续使用既有预算与完整路幅复核。旧JSON里的废弃字段可忽略读取，其他设置正常保留。语言契约明确记录此项下线原因。
- 将实际河流窗口修复提为可注入搜索的包内核心，生产入口继续绑定真实结构快照和精确采样，新增反例覆盖边缘湿段间的可行旁路、无解保留原路及取消传播。临时恢复旧预检与旧灯柱代码时，7项检查中3项失败，恢复后7项全部通过，日志build/verification-t4g-negative.log与build/verification-t4g-focused-restored.log。源文件按原始字节恢复。
- 材料预设编辑器区分尚未载入与草稿已被全部删除，窗口重建重新绑定当前草稿，删除后选择当前筛选内的条目。结构选择器保留重建前的搜索值，匹配模组或标签后不再二次过滤掉组内条目，目录缩进只累计一次，键盘与字符输入回到原版Screen事件分发。
- 清理三种无消费者结构列表类型、旧玩家箭头、未使用的Dock参数、两类灯柱的无用高度图读取及死回退方法。方块候选搜索统一Locale.ROOT。路灯和路牌普通运行异常仍按既有行为处理，取消与致命错误向上传播。灯柱真实place入口反例证明不再查询高度图，保留规划灯座。
- 九个植被Mixin共用VegetationRoadGuard，普通道路占地查询失败继续原特征，取消和致命错误保留。GenericVegetationFeatureMixin配置类名判断补齐Locale.ROOT。真实映射入口以两项Fabric GameTest验证；普通Fabric单测运行时的common映射不适合直接调用该入口，已移至GameTest。
- 逐项修正PathMetricsOps完整精确规划入口、观景水下玻璃封护、TargetYComputation跨度回写、RoadGradePlanner保护掩码与平滑土方、旧路探针自身排除、开局检查点及结构准备计时说明。结构占地的类说明从错误附着的枚举移回类。规划与性能配置注释按当前读取、单位、开关和预算重写，删除历史版本故事。旧路探针不再吞取消和致命错误。
- 两处写死198项配置的检查改为真实字段与唯一菜单绑定核对，关键局部修复间距和短跨宽度仍显式检查。27项定向架构、配置与规模检查通过。2655项离线回归、102项GameTest、Fabric测试与构建通过，日志build/verification-t4g-final.log，跳过、中止、失败均为零。26项Python检查、独立API及资源契约、18项验证入口和3项重试检查通过。
- 生产Java有效代码106385至106068行，净减317行；纯注释18217至17759行，净减458行，统计build/source-metrics-t4g.tsv。1277份维护代码均不超过1000有效行，最大979行，build/verification-t4g-sizes.log。全量Java独立英文注释扫描为零，build/english-comments-t4g.jsonl。全仓注释语义仍不能用该机器扫描替代，剩余恒定分支与跨度定位按调用继续核对。

### T4.3保护缺口、分层跨度与配置导出执行记录

- 删除两个恒定返回false的未知结构判定及永远无法进入的拒绝分支，去掉重复建筑查询。移除八个围绕旧保护缺口策略的无消费者及仅测试入口，原自测改为调用生产实际使用的跨度生成核心，核对连续中间缺口、分离缺口、端点缺口和全路被占用的实际跨度结果。同步修复原夹具把两个单点误写成连续区间的问题。
- 保护跨度生成复用中心站列表，不再分配只为判定总长度的整路距离数组；去掉未消费的精确采样参数和空重载。原建筑快照查询、逐格扫掠及保护区间生成继续走真实生产入口。
- 单次坐标定位收敛至RoadSpanStationIndex.firstCoordinateMatch，先匹配三维站点，再沿用第一同列站。隧道定位保留既有邻站漂移容差，ModeDpBridge修复只按XZ排序导致上层跨度绑定下层站的问题。严格规划的同坐标歧义处理、旧档施工末站回退与精确掩码权限有各自契约，按原语义保留，不统一扩大定位权限。
- 结构选择器全不选时向旧预测格式导出已发现结构的排除列表，避免空白名单的不限语义或默认村庄回退使道路重新启用。默认恢复及显式禁用仍可切换，新增配置导出反例。该修复以当前发现列表为范围，未来安装的新结构仍需按更新后的发现结果重新导出选择。
- 道路收尾使用genConfig的坡限快照，不在末次隧道角色整理时重新读取全局可变坡限。35项定向配置、自测、跨度与架构检查通过。完整2658项离线回归、102项GameTest、Fabric测试及构建通过，日志build/verification-t4h-complete.log，跳过、中止、失败均为零。26项Python检查和独立API、资源契约通过。
- 生产Java有效代码106068至105963行，净减105行，纯注释17759至17719行，净减40行，统计build/source-metrics-t4h.tsv。相对本次审查基线累计净减4709有效行。1278份维护代码均不超过1000行，最大979行，build/verification-t4h-sizes.log。
- Java词法扫描、Python正式分词、PowerShell正式词法器及内核/Gradle注释检查未发现项目自有英文说明注释，唯一保留的英文内核注释是运行期替换噪声表的机器标记；第三方Gradle包装器版权与原说明保留。证据build/english-comments-t4h.jsonl、build/english-other-comments.json、build/english-powershell-comments.json。机器扫描不能替代全部注释语义逐条通读，仍按对应文件增量复核。

### T4.3村口选择、粗搜索阶段与归属注释执行记录

- VillageLandingSearch承接村口选择、候选比选及已完成草稿的检查点交接。删除RawPathSearch中四层12至15参数的村口重载，搜索环境由一次构造持有，正式入口为四参数，注入村界采样的入口为七参数。既有换口、湿口、借道固定终点和超时交接用例转到拆出的真实入口。
- 粗搜索按山腰候选、地表绕坡和局部接坡分出独立方法，主候选方法由228行缩至168行，保持原候选比较和整路状态预算分配。CoarseClimbSplice从CoarseRouteSketch中的第二个顶层类型迁为独立文件，缺坡窗口和拼接净空归属更明确。
- 平面硬障碍及软势搜索返回后检查中断，不再将取消返回成无路或继续下一次搜索。新增两个反例在修改前均失败，build/verification-t4i-cancellation-negative.log；修改后相关100项定向检查通过，build/verification-t4i-focused.log。
- 删除读取过路村庄配置时的Throwable兜底。端点归属注释改为实际的登记身份、同标识盒、同族替代与附近推断流程，计数只记录未登记且附近推断失败。清理恒为空的日志参数、版本流水账和搬迁残句。河流查询超时的注释明确返回未知，长城说明改为实际查询和粗筛语义。
- 2660项离线回归、102项GameTest、Fabric测试及构建通过，日志build/verification-t4i-final.log。首轮全量检查发现整理脚本写入CRLF，恢复项目Java的LF后完整重跑通过。26项Python及独立API、资源契约通过。1280份维护代码均不超过1000有效行，最大979行。
- 生产Java有效代码105963至106009行，本批净增46行，来自职责拆分的声明及搜索阶段接口。纯注释17719至17665行，净减54行，build/source-metrics-t4i.tsv。相对审查基线累计净减4663有效行。独立英文说明扫描无新增结果。
- 全仓方法清单已刷新到build/method-inventory-t4i-all.tsv。局部改线仍有381行、16参数的搜索主体和多层重载，继续核对其水域计价、约束传递及采样职责。其他长方法按真实职责审查，规模阈值通过不表示结构整理已全部完成。整路与客户端实机仍归T5，隔离服暂停。

### T4.3局部改线约束、水价与取消交付执行记录

- LocalRouteSearch的搜索窗口统一为Window，障碍、隧道、净空、路宽及隔站坡限统一为Constraints。删除十二层findLocalRoute及三层searchLocalRoute重载，两个入口分别为六和七参数。十处生产调用与十四处既有测试调用按原约束迁入新入口，保留地表、深洞、冲突圆窗、固定端点及完整候选验收。
- 采样点枚举归入Bounds.positionsForRoute，圆域和网格外定稿端点仍按原规则请求精采。水域分档及临河代价归入WaterCostModel.LocalCosts，一轮搜索固定读取所得数值，保留涵洞开关、窄水宽度单位和禁用闸门后的基础水价。移除局部搜索三处仅包围配置读取的Throwable兜底与重复默认值。
- 新增配置快照回归覆盖关闭涵洞、修改窄水价、搜索快照不受后续配置写入影响及关闭分档后的基础水价。短路线在候选验收中被中断仍能返回成功的反例已复现，build/verification-t4j-cancellation-negative.log；入口、采样返回和候选交付边界补齐取消传播，全量修复后通过。
- 局部搜索主体从381行、16参数缩至295行、7参数，保留核心邻居展开顺序。清理错位缩进、历史版本流水账、错误重载计数和过水费用举例，说明实际预算、距离场和分档单位。水域距离场的湿列判据改注释为水深大于一格，避免把浅水说明为必然禁行。
- 2662项离线回归、102项GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4j-complete.log。26项Python及独立API、资源契约通过。1280份维护代码均不超过1000有效行，最大979行，build/verification-t4j-sizes.log。
- 生产Java有效代码106009至105863行，本批净减146行，纯注释17665至17549行，净减116行，build/source-metrics-t4j.tsv。相对审查基线累计净减4809有效行。依赖基线仅记录水价读取配置与局部搜索使用共用取消工具的新增实际依赖。中文说明扫描无新增英文说明。
- 已完成本批局部改线接口和水价职责整理。TargetYComputation、SegmentPaver、RoadProfileRecovery等长方法仍需按实际阶段继续核查，全仓注释语义尚未全部逐项结束。隔离服保持暂停，整路和客户端实机归T5。

### T4.3目标高程阶段、端点边界与无效声明执行记录

- TargetYComputation将端点锁高交给EndpointProfileOps.lockBoundaries，复用既有LegacyTargetProfile.BoundaryLocks，端点掩码由同一边界结果生成。结构交界精采、未知端点共享剖面与已发布主路接点的处理顺序保留，候选求解与默认旧链复用同一份端点边界。
- 已求得高程的相邻站跳变和桥岸边界日志归入TargetProfileDiagnostics。主高程方法从345行缩至209行，保留原跨度掩码、桥涵采样、DP恢复回调、旧式调坡及诊断开关。精确水样和实际跨度交接的66项定向回归通过，build/verification-t4k-focused.log。
- SurfaceGradeLimits移除两层仅围绕配置读取的Throwable兜底，继续按配置和有效模式计算挖填及覆土。删去全仓零引用的包内VILLAGE_GAP_BELOW_TOLERANCE常量。端点归属与保护缺口测试直接使用包内生产算法，删除两层同参ForTest转发包装，保护跨度的近端点说明改为实际的最近边界判据。
- 清理高程入口、端点模块及挖填限制中的版本流水账、错误纯计算说明和已失效的调度顺序描述。项目Java说明注释扫描无新增英文结果，全仓注释语义继续按文件复核。
- 2662项离线回归、102项GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4k-complete.log。26项Python及独立API、资源契约通过。1281份维护代码均不超过1000有效行，最大979行，build/verification-t4k-sizes.log。
- 生产Java有效代码保持105863行，拆分新增声明与死代码删除在本批相抵，纯注释17549至17480行，净减69行，build/source-metrics-t4k.tsv。相对审查基线累计净减4809有效行。当前方法清单为build/method-inventory-t4k-all.tsv。
- 本轮连续三批完成村口、局部改线和目标高程的职责整理。SegmentPaver、RoadProfileRecovery及部分施工和运行期长方法仍需逐阶段审查，完整注释语义复核仍在进行。隔离服继续暂停，整路、旧档和客户端实机归T5。

### T4.3铺装阶段与材料职责执行记录

- SegmentPaver保留既有铺装入口与纯铺面几何，实际逐站施工迁入SegmentPavingWork。该实例持有本次世界、配置、定稿高程、随机源、保护查询和拒单收集器，实际铺装方法由246行、17参数缩至168行、5参数。流体净空检查与普通路基准备分别拆为独立阶段。
- PavingMaterials统一显式选材、自然路群系预设和群系回退。每站内复用相同群系的解析结果，人工材料选择仅构造一次，随机消费仍发生在原逐列铺设位置。纯铺面材质核对也复用相同自然预设入口。
- 逐列长城保护、匹配既有路基、洞口明挖、洞身净空、半砖落点、一格空腔补撑及当前区块归属保持既有规则。支撑计数改名为LIP_SUPPORTS并修正原有“路肩关闭”的误导注释，清理版本流水账和已失效拒建说明。
- 39项铺装与施工调用定向检查通过，build/verification-t4l-focused.log。完整2662项离线回归、102项GameTest、Fabric测试及构建通过，build/verification-t4l-complete.log。26项Python和独立API、资源契约通过。1283份维护代码均不超过1000有效行，最大979行。
- 生产Java有效代码105863至105930行，实例状态、材料类型及阶段声明使本批净增67行，纯注释17480至17456行，净减24行，build/source-metrics-t4l.tsv。相对审查基线累计净减4742有效行。本批选择明确施工职责及参数归属，保留公开入口兼容。剖面恢复协调、剩余施工编排和全量注释语义继续核查，隔离服暂停。

### T4.3剖面恢复会话与失败回传执行记录

- ProfileRecoverySession持有一次恢复使用的路宽、求坡、村口、局部搜索、失败回调和共享平台预算。递归由十参数缩为四参数，只交接当前几何、剩余轮次、已验收剖面和本轮整格接坡入口。侧移后完整路幅复核独立为finishCandidate，协调主方法由196行缩至151行。
- RoadProfileRecovery保留原入口、外侧草稿锁高作用域、平台约束、施工元数据和终验算法。会话继续在原ProfileCandidateScope内创建和执行，递归共用同一平台额度，保持村口、旧式完整走廊、平台、横移、局部改线和整格接坡的原有次序。
- 失败快照回调中的直接取消及CompletionException包装取消原先被普通异常兜底吞掉，短剖面也能在求解中断后返回成功。三个反例在修改前均失败，build/verification-t4m-cancellation-negative.log。失败回传、剖面终验及恢复边界统一保留取消，普通快照写入失败继续保留真实路幅拒绝，原旧走廊恢复中的重复取消catch收敛为共用异常分类。
- 新增ProfileRecoveryCancellationTest并接入完整套件，56项恢复、完整走廊及失败快照定向检查通过，build/verification-t4m-focused.log。完整2666项离线回归、102项GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4m-complete.log。26项Python及独立API、资源契约通过。
- 1285份维护代码均不超过1000有效行，最大979行，build/verification-t4m-sizes.log。生产Java有效代码105930至105960行，本批净增30行，来自恢复会话声明和取消交付边界，纯注释17456至17459行，净增3行，build/source-metrics-t4m.tsv。相对审查基线累计净减4712有效行。
- 本轮铺装与剖面恢复两批已完成记录范围，生产有效代码合计净增97行。剩余施工站编排、部分运行期长方法及全量注释语义继续逐项核查，真实整路、客户端和旧档确认仍归T5，隔离服暂停。

### T4.3施工站阶段与失败后装饰执行记录

- ConstructionStationWork按归属判断、浮标、桥梁、铺装和装饰组织本站，accept由约218行缩至55行，桥梁47行、铺装49行。移除二十四个输入别名及拒绝后重复fail，桥梁按模板、程序桥和实际建成记录继续原次序执行。
- 隧道或铺面失败后原入口仍会规划岸边路牌，无明确拒绝原因的失败还可能进入普通装饰。新增反例修改前失败，build/verification-t4n-decoration-negative.log。同步隧道回调将完整施工结果交回本站，失败在装饰前退出，临时缺列仍只撤回本站认领并原样抛回区块事务。修正状态注释中已失效的隧道拒建回写地表高度说明。
- 保留冻结旧循环的实际事件对拍，覆盖四种施工模式和全部二十四种分批大小，明确剔除旧循环给失败第十站规划路牌的错误事件。删除重复的源码循环快照与大段文本替换式断言，架构检查保留四个施工端口的当前区块及Deferred边界。实际端口同时核对区块原引用、两种桥的定稿脚底高程，新增缺列在四个铺装阶段抛出时的认领释放检查。
- 57项定向检查通过，build/verification-t4n-focused.log。完整回归首次发现旧高程守卫绑定局部变量写法，调整为阶段接线和实际高程参数后，2668项离线回归、102项GameTest、Fabric测试及构建全部通过，build/verification-t4n-complete.log。26项Python和独立API、资源契约通过。
- 生产Java有效代码105960至105937行，净减23行，纯注释17459至17453行，净减6行，build/source-metrics-t4n.tsv。1285份维护代码均不超过1000有效行，最大979行，build/verification-t4n-sizes.log。全量Java英文说明注释扫描为零。继续运行期调度与注释语义复核，隔离服暂停。

### T4.3运行期调度职责与配置兜底执行记录

- RoadTaskExecutor的tick由111行缩至54行，手绘活动数和优先计时归updatePlayerRoutePriority，取得共享许可后的登记、提交与失败恢复归submitGeneration。手绘预加载继续在暂停判断前推进，任务完成、取消和服务端状态回传沿原入口执行。
- ConfigService在初始化、解码及应用配置时已提供完整默认对象。删除运行期容量、手绘优先容量、暂停豁免和优先时限中的重复配置兜底，移除isPlayerRouteSafe包装，三处生产调用直接读取原手绘登记表。暂停原因字符串的空值、空白处理和实际配置边界继续由各自契约决定。
- 并排改线的正式重建入口原先吞掉CompletionException包装的取消与致命异常。新增GenerationFailurePropagationTest从实际注册表读取入口抛出异常，四项中两个反例在旧代码上失败，build/verification-t4o-reroute-negative.log。修复后保留原取消和致命原因，普通世界读取失败仍返回null供调用方保留原路，接入完整套件。
- 清理统一异常分类之后不可达的取消判断与重复去重撤销。PlayerRoutePriority重写历史叙述、错位字段注释和固定十分钟说明，开始与超时日志使用当前配置，长时日志仅报告实际持续时间和剩余连接。施工状态注释进一步核实为本片段共同读取的逐站剖面。
- 80项定向回归通过，build/verification-t4o-focused.log。完整2672项离线回归、102项GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4o-complete.log。26项Python和独立API、资源契约通过。真实依赖基线同步为四项显式导入增加、七项全限定引用减少，包关系没有新增双向对。
- 生产Java有效代码105937至105887行，本批净减50行，纯注释17453至17358行，净减95行，build/source-metrics-t4o.tsv。相对独立审查基线累计净减4785有效行，本轮两批合计净减73行。1286份维护代码均不超过1000有效行，最大979行，build/verification-t4o-sizes.log。全量Java英文说明注释扫描为零。
- 后续继续开局最终发布、异步规划长方法和全量中文注释语义复核，运行期共享许可在优先刷新及生命周期交接中的核算仍需核对。整路、客户端及旧档实机仍归T5，隔离服暂停。

### T4.3共享许可、迟到任务与开局单路发布执行记录

- 两个真实预算入口反例先复现失败，build/verification-t4p-slots-negative.log。手绘优先刷新曾重新补满已占用许可，旧任务在生命周期重置后也会扣减新任务计数。RuntimeGenerationBudget改为记录实际在途数，每次取得的Permit只归还一次，调度刷新仅提供本次上限。普通通道的资源建议继续限制自身任务数，共享额度使用对应普通或手绘预算。
- 普通和闲时任务分别持有原计数器及许可，生命周期替换预算和计数实例。闲时归属表与在途表同样按生命周期替换，在途表登记具体任务，迟到收尾按原表和原任务清理。同一连接新任务的登记、共享许可和队列占位受到对应反例覆盖。
- 两个闲时入口合并到submitPlannedConnection，状态接纳失败和任务提交失败都归还本次额度。普通和闲时提交改用既有ThreadPoolManager.runAsync，结果完成或取消负责释放登记，覆盖排队取消时正文finally未执行的情形。旧空任务夹具改为真实任务及许可，删除由夹具维系的空任务收尾分支。生产异步接线守卫补充两个实际提交入口。
- 新增RuntimeSlotAccountingTest并接入完整套件，十二项覆盖优先刷新、容量下调、自动优先、重复归还、并发竞争、生命周期、迟到清理、排队取消和先完成后登记。许可阶段78项定向检查通过，build/verification-t4p-focused.log，随后与开局终验共101项定向检查通过，build/verification-t4q-focused.log。最后增加旧结果取消不撤销新连接占位的回归，随最终完整套件验证。
- InitialFinalRoadProcessor接管单路合并修复、发布几何、水域、结构及桥隧角色收尾。协调入口171行缩至18行，环境构造五参数、单路入口三参数，水域47行、结构39行。PublicationCandidate保留已验收候选及原路校验，既有修复顺序、原路回退、缺口处理和本路缓存清理继续由实际入口回归覆盖。批次持久化与连接状态回写仍由InitialRoutePersistOps负责。
- 最终2684项离线回归、102项GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4q-complete.log。26项Python及25份独立API文件、82份资源契约通过。全部1289份维护代码不超过1000有效行，最大979行，build/verification-t4q-sizes.log。全量Java英文说明注释扫描为零，注释准确性仍按文件继续复核。
- 许可阶段生产有效代码总量保持105887行，最后区分共享与通道预算及单路职责声明使本轮最终105950行，较上批净增63行，纯注释17358至17364行，净增6行，build/source-metrics-t4q.tsv。相对独立审查基线累计净减4722有效行。本轮选择保留明确的许可归属和发布阶段，规模增加如实记录。
- 剩余代码继续审查AsyncPlanningOps的多轮上下文与长参数、InitialRoutePersistOps的批次持久化主方法，以及全量中文注释语义。共享许可刷新和本批记录的迟到计数已修复，真实整路、客户端、旧档及完整性能仍归T5，隔离服暂停。

### T4.3自适应规划重试与开局批次发布执行记录

- AdaptivePlanningSession持有一次规划的世界、纪元、核心范围、角色、既有连接和累计计时，接管拓扑、结构快照、地形求解、走廊准备、扩域和发布。原十参数单轮、十一参数递归改为无参数单轮与单参数轮次交接。原RoadPlanningService尾部专属模型一并归入会话，AsyncPlanningOps保留三个既有规划入口。
- 缺路径连接原先也进入本轮已处理键集合，下一轮拓扑会把它过滤，导致扩域无法补齐。现在保留已完成草稿并重新选择缺稿、越界退回及新增连接。非开局批次部分成功时原先跳过成功路径的走廊快照，现在按实际成功路径准备，完整覆盖要求留到多轮结束统一判断。两项反例在旧分支失败，另有越界回退覆盖，build/verification-t4r-retry-negative.log。
- InitialRoadBatchPublisher持有本批终验环境与统计，分离主网络合并、终验收集、入库回执和沿路内容。入库前重复维护、最终又清空重建的边集合已删除。备选分区和终验收集归发布器，相关回归直接使用实际生产入口，移除测试独占的旧收集委托。
- 终验提交中途拒绝或致命错误会取消此前已提交的未完成任务。存储拒绝交付时，先判断取消再按回执筛除未接纳道路，避免清空列表后返回空成功。三项批次反例在原有错误分支失败，build/verification-t4r-batch-negative.log。收集和接缝复验统一复用TaskFailures传播包装取消、中断及致命错误，普通单路失败继续保留其余成功结果。
- AdaptiveCandidateBounds按当前公式与跨路耦合边界重写说明，修正X/Z数组使用公共前缀的注释。合并入口回归说明移除旧行号、方法签名与历史自述，两个纯注释文件经词法比较确认业务令牌一致，build/verification-t4r-comment-tokens.log。全量Java英文说明注释扫描为零，build/english-comments-t4r.jsonl，注释语义仍逐文件核对。
- 129项定向检查通过，最终2690项离线回归、102项本地GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4r-complete.log。26项Python与25份独立API、82份资源契约通过。1293份维护代码均不超过1000有效行，最大979行，build/verification-t4r-sizes.log。
- 生产Java有效代码保持105950行，拆分声明与提交清理的增加由重复状态和长参数删除抵消，纯注释17364至17216行，净减148行，build/source-metrics-t4r.tsv。相对独立审查基线累计净减4722有效行。异步总耗时计时起点随会话创建移到既有连接读取后，细分阶段仍分别累计实际耗时。
- 后续继续结构存储的编解码与扫描窗口归属、接驳服务的世界级协调，以及开局逐波生成长方法和中文注释语义。真实整路、客户端、旧档与完整性能仍归T5，隔离服暂停。

### T4.3结构存储与存量接驳归属执行记录

- StructureFileCodec接管BlockPos坐标适配、JSON读写、普通IO失败与损坏隔离。结构状态规范化仍由存储业务提供，规范化位于原有解析错误边界内。StateData字段、structures目录、state.json文件名、坐标字段及存档JSON形式保留原语义，故障读空表不能覆盖恢复文件。
- StructureScanWindowTracker收拢扫描认领与窗口键。旧瓦片入口和当前窗口入口共用claimScanKey，删除两份相同的十分钟认领逻辑。负秒数为扫描中、正秒数为完成、零值立即重试，旧FNV窗口键和X/Z瓦片键继续按原存档解释。
- failedFallbackAttempts在读取规范化时补全，删除读写业务中的重复空值分支。核对构造、读取失败和正常加载入口后，清理私有桶失效、抑制查询及已规范化结构表的重复空值检查。外部输入和旧档字段的必要兼容仍在各自入口处理。
- RoadSnapService的世界查询、异步调度与串行协调移至已有StoredRoadJunctionCoordinator，原公开同步及异步入口继续委托。移除只被原同步入口使用的snapRoadList、重复重入同步锁、无消费的旧比例常量，以及真实ServerLevel和列表返回契约下的无效空值分支。几何计算继续留在postprocess，后处理包移除了线程池与生命周期依赖，公开委托仍保留接驳依赖。
- 修正结构桶实际为256格、快照从健康内存重建和写失败失效的说明，删除固定性能倍数与历史叙述。新增StructureStateCompatibilityTest十项，覆盖认领前后、599与600秒、完成及未来时间戳、三个历史窗口键、旧JSON坐标和连接状态往返、显式空集合补全及瞬态字段排除。129项定向回归通过，build/verification-t4s-focused.log。
- 最终2700项离线回归、102项本地GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4s-complete.log。既有真实文件故障链继续接入完整套件。26项Python、25份独立API及82份资源契约通过，build/verification-t4s-contract.log。真实依赖基线同步记录职责移动，没有新增包双向关系。
- 生产Java有效代码105950至105946行，本批净减4行，纯注释17216至17193行，净减23行，build/source-metrics-t4s.tsv。结构存储主文件776至670有效行，编解码78行，扫描策略26行，接驳几何服务618至581行。1296份维护代码均不超过1000有效行，最大979行，build/verification-t4s-sizes.log。全量Java英文说明注释扫描为零，build/english-comments-t4s.jsonl。
- 本轮两批相对独立审查基线累计净减4726有效行。后续继续InitialRoadGenerationCoordinator的逐波生成与局部修复，以及RoadChunkStore快照读取、分片写入和相关中文注释语义。真实整路、客户端、旧档与完整性能仍归T5，隔离服暂停。

### T4.3开局逐波生成与提交收尾执行记录

- InitialRoadGenerationCoordinator按任务准备、关联模组预热、逐波生成、借道备选和实际发布组织主流程，原157行协调入口拆为17行静态生命周期入口与18行实例主流程，生产有效代码412至144行。InitialRouteWaves持有本批世界和结果，首轮、局修、可重生成筛选、单路选择及较差修复稿回退各有实际入口。
- 初始精度策略固定只交付玩家选择的一档，删除旧tiers字段、多档循环和不可达后续精度分支。初始批次仍读取既有公开精度策略，局部修复保持独立精度及已有配置语义，保护缺口移交阈值未更改。借道保持备选，局修与最终结案不覆盖已选择的有效借道结果。
- 局修建筑冲突结案原先丢掉最早的ProfileConflict，又以resolved.size把失败计入成路。两个反例在原错误分支失败，build/verification-t4t-waves-negative.log。现在结案携带最早实测拒绝，InitialRouteBatch统一统计可用与失败，局修阶段把明确失败结案，最终批次冻结真实道路和连接结果。
- 首轮道路生成和高度预取原先在收集清理范围之外逐项提交，中途拒绝会留下已提交任务。InitialTaskSubmissions统一提交边界，普通拒绝或致命错误均取消未完成前序任务，保留原异常及已完成结果。预取异常展开完整ExecutionException与CompletionException链，包装致命错误结束批次。三项提交及预取反例在原错误分支失败，build/verification-t4t-submission-negative.log。
- 新增十六项真实结果收集与提交边界检查，涵盖较差修复回退、无缺口修复、失败原稿保留、补边资格、配置移交、失败原因、阶段计数、借道结果保留、冻结结果、部分提交取消和预取致命失败。134项定向检查通过，build/verification-t4t-focused.log。
- 最终2716项离线回归、102项本地GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4t-complete.log。26项Python及25份独立API、82份资源契约通过。1300份维护代码均不超过1000有效行，最大979行，build/verification-t4t-sizes.log。全量Java英文说明注释扫描为零。
- 生产Java有效代码105946至105952行，本批净增6行，纯注释17193至17169行，净减24行，build/source-metrics-t4t.tsv。相对独立审查基线累计净减4720有效行。剔除过时检查点恢复承诺和错位构造器注释，各阶段按当前实际职责说明。下一批继续RoadChunkStore快照读取、分片写入及中文注释语义，T5真实整路与客户端等项目仍保留，隔离服暂停。

### T4.3道路快照文件与事务边界执行记录

- RoadSnapshotFiles接管索引JSON、聚合NBT、根格式、派生分片及旧代次文件清理。RoadChunkStore继续拥有世界写锁、施工台账撤销、只读降级、恢复限频和AtomicReference快照发布。原无消费的包内chunkPath委托已移除，公开存储入口继续可用。
- 读取按索引解析、道路条目读取、旧格式规范化和派生分片验证组织。暂时读失败继续限制写入，结构性不可用条目与修复需要分别记录。写入按根格式、聚合道路、变化分片、最终索引和旧文件清理顺序执行，派生修复清单由存储事务显式交接，失败继续保留待修复状态。
- 编译拆分前RoadChunkStore作为独立对照，同一组新增、追加、重复提交、改高程、删除、重开、缺分片重建、聚合文件缺失后恢复、清空和重加共十个阶段，126份实际文件的SHA-256摘要逐项一致，build/verification-t4u-byte-parity.log。对照只覆盖这些实际操作，不替代旧世界与整路实机确认。
- 现有锁文件、索引保留、同实例恢复、失败修复重试、元数据内容、道路提交重放和施工台账共63项定向回归通过，build/verification-t4u-focused.log。该批通过既有真实文件入口验证，未增加仅复述实现的正式测试。道路读取故障测试说明删除旧实现长篇叙述和过时私有方法引用，纯注释令牌一致，build/verification-t4u-comment-tokens.log。
- 最终2716项离线回归、102项本地GameTest、Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4u-complete.log。26项Python及25份独立API、82份资源契约通过。1301份维护代码均不超过1000有效行，最大979行，build/verification-t4u-sizes.log。全量Java英文说明注释扫描为零。
- 生产Java有效代码105952至105977行，本批净增25行，纯注释17169至17129行，净减40行，build/source-metrics-t4u.tsv。RoadChunkStore由750至464有效行，RoadSnapshotFiles为311行。职责分离增加了字段、阶段声明和读取结果类型，规模变化如实记录。本轮两批合计净增31有效行，相对独立审查基线累计净减4695行。
- 本轮明确的开局波次与道路分片存储整理已完成对应代码和本地验证，后续继续全仓中文注释语义与其余实际调用链的长方法收尾。真实整路、旧档、客户端、多存档、关联模组组合与完整性能仍按T5保留，隔离服暂停。

### T4.3精确采样文件缓存职责执行记录

- FileBackedAccurateSampleStore保留文件存储入口、世界指纹命名空间、瓦片锁、解码缓存和关闭租约。SparseAccurateTile承担覆盖列、整块与网格合并、瓦片坐标和正文布局，SparseAccurateTileCodec承担版本与指纹头、CRC32C及Deflate。新增类均为同包实现。合并两份重复瓦片读取方法，明确缺失、损坏和暂时IO失败的处理。
- 类注释集中说明访问租约与同瓦片串行，删除五处相同说明。正文布局、编解码失败结果及临时网格的独占归属用中文记录。RoadChunkStore缺口追加经调用链核对保持原指纹，本批未据假设增加空值恢复分支。
- 修改前实现独立编译，新增稀疏列、整块合并、跨瓦片网格、重开和覆盖更新五个阶段，31份实际文件SHA-256摘要逐项一致，build/verification-t4v-byte-parity.log。新旧实现交叉读取对方保存的完整区块和稀疏列通过，build/verification-t4v-cross-read.log。
- 10项真实文件故障与关闭并发回归、88项采样链回归通过，build/verification-t4v-focused.log与build/verification-t4v-sampling-correct-cwd.log。首次采样定向执行使用仓库根目录，依赖模块相对源码路径的一项测试失败，随后在common目录完整复跑通过。该批沿用正式入口回归，未新增仅复述拆分实现的测试。
- 最终2716项离线回归、102项本地GameTest、Fabric测试及构建通过，build/verification-t4v-complete.log。26项Python、25份独立API及82份资源契约通过。1303份维护代码均不超过1000有效行，最大979行，全量Java英文说明注释扫描为零。
- 生产Java有效代码105977至105974行，净减3行，纯注释17129至17132行，净增3行，build/source-metrics-t4v.tsv。原存储类624至341有效行，瓦片183行，编解码97行。persistence到pathfinding显式导入由6至8，来自瓦片对两个样本模型的引用，没有新增包依赖方向或双向关系。累计相对独立审查基线净减4698行。
- 精采文件缓存整理完成对应代码与本地验证，线程池配置兜底、私有转发及历史说明继续复核。全仓中文注释语义继续按文件推进，T5实机范围保持待确认，隔离服暂停。

### T4.3线程池预算与中文契约执行记录

- 实际GRADE_REPAIR提交入口首次建池时，RuntimeLoadPolicy预算查询抛出的AssertionError与OutOfMemoryError会被ThreadPoolManager的Throwable兜底吞掉，随后继续按默认容量创建线程池并接收任务。两项反例在修改前失败，build/verification-t4w-budget-negative.log；移除兜底后原错误向提交方传播，线程池未创建。
- ConfigService始终持有已构造默认配置，加载与编辑在校验后发布。清理线程占空比、局修配置、共享容量及开局配置读取的重复Throwable兜底，局修预算查询直接使用已有API故障隔离。普通IllegalStateException与NoClassDefFoundError提供方故障仍可完成实际局修任务，两项正例通过。
- 删除开局和结构容量的私有转发、开局配置包装及地图恒定容量方法，地图建池参数收归实际固定容量。清理重复数值限幅。角色视图、物理池、地图线程优先级与退休顺序的中文说明按当前实现重写，去掉过时角色数量、物理池数量及版本排查流水账。
- 135项线程生命周期、容量、负载、CPU采样、配置与架构定向检查通过，build/verification-t4w-focused-final.log。新增四项正式回归包含两个修改前已复现的致命失败反例和两个普通故障可继续执行的正例。
- 最终2720项离线回归、102项本地GameTest、7项Fabric测试及构建通过，跳过、中止、失败均为零，build/verification-t4w-complete.log。26项Python、25份独立API、82份资源契约及最终JAR独立API验包通过。1303份维护代码均不超过1000有效行，最大979行，全量Java英文说明注释扫描为零。
- 生产Java有效代码105974至105943行，本批净减31行，纯注释17132至17098行，净减34行，build/source-metrics-t4w.tsv。ThreadPoolManager由738至707有效行。本轮精采文件缓存与线程池两批合计净减34行，累计相对独立审查基线110672行净减4729行。
- 本批代码与本地验证完成。全仓注释语义仍按实际调用链逐文件复核，RuntimeLoadPolicy尚有过时死锁下限及历史预算说明待核对，不能据本批线程池整理认定相关全链已审完。T5整路、旧档、客户端、多存档、整包组合及完整性能继续保留待确认，隔离服暂停。

### 需要专门整理的文件与归属

本批逐文件执行以[94份候选清单](docs/J9-逐文件整理清单.md)为准，其中已处理15项、判保留7项、待核读72项。下表保留各类职责方向，实际动作及关闭证据写入逐文件状态。

| 文件或代码组 | 拆分或分类方向 | 必须保留的实际契约 |
| --- | --- | --- |
| Road、InitialRoadGenerationCoordinator | 分离单路定稿、逐波生成、水域恢复和发布步骤，缩短主流程方法。 | 正式入口的阶段顺序、有效剖面、取消传播及提交结果。 |
| RoadPathCalculator、RoadProfileRecovery、RawPathSearch、PathSpanExtractor | 按高度修复、恢复协调、村口接入、候选搜索、水域跨度和陆地隧道等实际责任拆分。 | 原有调用方、求解模式和合法输入范围。 |
| TargetYComputation、LocalRouteSearch、SegmentPaver、TargetProfileSolver及Repair | 使用已有数据模型或必要参数对象收拢长参数列表，删除确认重复的重载。 | 世界读取、配置快照、纯计算及副作用的归属。 |
| ThreadPoolManager、AccurateGradeRepairPlanner、InitialGenerationProgressTracker | 分清执行器生命周期、容量调节、结构缓存及采样遥测，减少基础层反向依赖调度业务。 | 线程数、优先级、停止和状态释放语义。 |
| RoadSnapService | 分离几何接驳与世界级校验、存储协调。 | 主次路修改与提交的一致性。 |
| StructureFileStorage、RoadChunkStore、FileBackedAccurateSampleStore | 按编解码、存储事务、扫描窗口、内存瓦片等实际责任分离。 | 旧存档格式、原子写、损坏隔离和普通IO重试。 |
| RoadConstructionVolumePlanner及桥隧实现 | 共用实际几何规则，核实是否需要独立的体积枚举实现。 | 规划体积与落块一致，施工按区块归属。 |
| MapNetworkFabric、地图共享DTO、route/editor | 客户端交互归client，共享模型归公共包，服务端查询和网络注册按环境分类。 | 网络字段、客户端状态与服务端入口的调用范围。 |
| PlannedPathKey、FileStorageIO、求解bridge、AvoidanceObstacleField | 基础值对象与IO工具放入合适基础包，消除求解适配与物理桥梁的命名歧义，测试夹具归测试源集。 | 路径缓存三维身份、旧文件格式及真实外部包名引用。 |
| ChineseRoadWeaverNames、Words、Dictionary | 清理反编译变量与重复读盘，评估词表资源化，集中翻译加载。 | 既有名称映射和语言处理语义。 |

### 中文注释与每批完成条件

- 项目自有生产、测试、GameTest、脚本和内核注释使用中文。版权、许可证、类型名、标签及必要技术标识按实际用途保留。
- 文件头与package-info说明实际职责和边界。类和方法注释写明需要维护的输入输出、所有权、线程约束、取消、失败结果及存储副作用。行内注释解释业务原因和关键顺序。
- 逐项纠正hasPhase、洞口安全、观景封水、完整规划回退、跨度回写、平滑土方和检查点落盘等语义错误，清理过时行号、版本流水账、错位Javadoc及断链。
- 非关键渲染、配置和装饰已补源码复查并修复确认问题。维护脚本完成入口、规模及中文说明检查，完整注释语义仍按文件增量复核，客户端实际操作归T5。中文覆盖率与注释准确性分别记录。
- 功能修改补实际缺陷的针对性反例，普通异常、取消与致命错误分别验证。纯文件移动和注释修订执行与影响范围相称的检查。
- 完整交付检查离线回归、fabric测试、GameTest、Fabric构建、Python契约和证据测试，并核对测试任务真实执行范围。记录日志、结果、有效代码行、注释行和实际依赖变化。
- 每项最终记为已复现并修复、核实后排除或仍待验证，并记录入口与理由。批次完成后更新本节及HANDOFF。

## 此前0.9.321交付基线与记录

- 当前代码版本为0.9.321，代码提交为ccc3f2314b4c6ba8d57e7bf580c86a9e4f434135，对应发布清单为build/validation321/release.json。独立审核对照起点为d3ace5aff9319d78bc99fd3da7b7e36deb623a2a，上一轮0.9.320证据仍保存在build/validation320/release.json，旧版功能对照仍固定在2c6547a683f6219a5b7c9c4d9f871a77cf3751e0。0.9.319证据保存在build/validation319/release.json。
- 此前Antigravity报告的17组问题已逐项复核并处理当轮代码范围。Q1、Q4按真实调用与既有反例排除，Q2、Q3已修正，Q5保留实机确认范围。新增全仓独立审查待办见本文开头的T1至T5。
- 隔离服保持用户指定的暂停状态。代码审查、修复、结构整理及本地验证可以继续推进，真实整路通行在恢复隔离服后确认。
- 0.9.321独立审核修复与本地验证完成，2573项离线回归、89项GameTest及Fabric构建通过，跳过、中止、失败均为零。日志为build/verification-09321.log。775份生产Java中，3421份成员Javadoc正文均含中文。独立审核另发现并纠正了中文注释中的语义错误。
- 当前交接见[HANDOFF.md](HANDOFF.md)，原任务记录完整保存在[历史任务](docs/archive/TASKS-2026-12-07.md)，历版证据见[历史交接](docs/archive/HANDOFF-2026-12-07.md)。

## 此前批次的推进顺序与完成条件

第一批处理高程保留和接坡，第二批处理合并与发布依赖，第三批处理开局和粗寻路，第四批处理施工续建，第五批收拢跨模块结构，第六批执行整包行为确认。第三、第四批中可独立的小修可以提前提交。

本轮同时完成对应功能修复、重复逻辑精简、注释纠偏与必要回归。代码、回归和依赖基线一同提交，当前文档另行记录完成范围与证据。

状态以“待复现、待修复、代码与本地验证完成、实机待确认、已完成、已排除”记录。报告编号用于回溯来源，实际结论随复现结果更新。

## 第一批　保留修复高度，接平桥隧与端点

| 编号 | 任务与来源 | 完成条件 | 随批整理 | 状态 |
| --- | --- | --- | --- | --- |
| A1 | 保留施工修复后的targetY，刷新改线走廊。报告1，已复现并修复。涉及Road、TargetYComputation、RoadPathCalculator。 | 覆盖同XZ只改高程及真正XZ改线；后续桥隧处理保留有效修复，结构检查使用新走廊；正式调用入口能保留可施工结果。 | 明确“求新剖面”和“整理已有剖面”的职责，删除相同几何下多余的整路重算。 | 代码与本地验证完成 |
| A2 | 未知端点采样失败的高度处理。报告9，源码已定位。涉及RoadPlanningService、UnknownEndpointHeightRegistry。 | 单列失败不会以Y=0参与共享高度协商；取消向上传播；合法的真实Y=0仍可使用。 | 让采样失败表达与调用方一致，修正“缺样不能当已验证地面”与实现矛盾的注释。 | 代码与本地验证完成 |
| A3 | 海桥转洞后的掩码及末次端点接坡。报告12，掩码风险已定位，最终接坡反例已覆盖。涉及LegacyTargetProfile、EndpointProfileOps。 | 以转换后跨度参与连续调坡；以配置和显式整格许可检查最终接坡；覆盖两端锁高、短路、海底转洞和不同站距。 | 收拢跨度变化后的掩码更新，明确锁高、限坡和物理跨度各自的调用次序。 | 代码与本地验证完成 |
| A4 | 结构绕行后的快照、最终数据，以及观景洞壳的动态净空。报告16，分项复核。 | 改XZ后检查实际走廊和最终数据；调整隧道净空后，洞壳计划、施工体积和落块使用一致尺寸。 | 核对RoadTunnelBuilder及洞壳调用者，统一尺寸来源，纠正“冻结配置”等失实描述。 | 代码与本地验证完成 |
| A5 | 默认旧式求坡的重复分配与候选收尾顺序。报告中的维护建议，默认路径分配已复核。 | 旧式路径省去无消费者的DP预克隆；启用DP/AB时继续提供所需输入；通过实际调用次数或分配证据核对收益。 | 核对finalizeTunnelRoles与去抖的顺序，减少失效角色缓存的重复计算。 | 代码与本地验证完成 |

## 第二批　合并失败恢复正确道路，统一发布依赖

| 编号 | 任务与来源 | 完成条件 | 随批整理 | 状态 |
| --- | --- | --- | --- | --- |
| B1 | 并排改线保持原始所有者键与结构身份。报告2，源码已定位。涉及ParallelOverlapResolver。 | 村界裁切后的站点用于几何，原连接身份用于所有者和快照；改线后能找到原稿并正确更新连接状态。 | 分清原始连接与施工端点的命名，修正“缺快照会空检查继续”的不准确归因，按实际异常路径复现。 | 代码与本地验证完成 |
| B2 | 修复合并回退对象及并排改道结果被覆盖。报告3，源码已定位。涉及JunctionBatchCoordinator、ParallelOverlapResolver。 | 校验失败退回合并前可用原稿；未验证候选不登记已精修；部分合并后的有效改道不会被旧任务覆盖。 | 明确各阶段产物与原稿的归属，删除已经与调用顺序矛盾的历史兜底注释。 | 代码与本地验证完成 |
| B3 | 同批主路、次路及降高修改的一致性。报告4，依赖链反例已覆盖。 | 覆盖主路失败、主路回退、次路回退和依赖链；实际保留的次路能接上实际保留的主路；优先恢复可用独立路线。 | 复用已有借道匹配和几何契约，按最终几何验证依赖，避免仅因无关内容指纹变化就丢路。 | 代码与本地验证完成 |
| B4 | 运行期合并计算与存储提交。报告11，源码已定位。涉及Road、ExistingRoadJunctionService、RoadShardStorage。 | 合并后的高度、水域、结构处理失败能恢复可用原路；失败的次路不会遗留提前写入的主路降高；处理重试及并发更新。 | 清楚划分候选计算、检查与提交的副作用，减少开局、运行期重复编排。 | 代码与本地验证完成 |
| B5 | 二维所有者与三维规划键的边界。报告8，失配风险已定位。 | 非零Y连接在发布、状态写回及自匹配时一致；玩家指定高度的规划缓存继续区分不同Y；覆盖反向连接。 | 在调用边界统一身份比较，保留PlannedPathKey的完整坐标用途，先逐项区分已有坐标键语义。 | 代码与本地验证完成 |
| B6 | 连接状态依赖实际入库结果。报告17b，实际入库反例已覆盖。 | 存储拒绝单路、停服拒写及部分交付时，成功状态对应真实保存的道路；不会把区块键当道路指纹使用。 | 对齐存储返回值、调用方和日志含义，复用现有提交结果表示。 | 代码与本地验证完成 |
| B7 | 并行最终处理的Streams会话故障范围。报告维护建议，已复核。 | 一路查询失败不会意外使其它健康道路失去应有数据；底层可共享缓存与单路故障状态的归属清楚。 | 根据实际线程与会话生命周期整理复用层级，补注释说明并发和熔断范围。 | 代码与本地验证完成 |

## 第三批　开局、粗寻路与路径缓存继续交接可用成果

| 编号 | 任务与来源 | 完成条件 | 随批整理 | 状态 |
| --- | --- | --- | --- | --- |
| C1 | 贯通取消、中断和致命错误的处理。报告5，源码已定位。涉及RoadTaskExecutor、RoadGenerationService、InitialRouteSubmitOps、RouteRefinementOps、InitialPlanWaiter。 | 取消不会降格成普通无路并误记开局完成；中断标记保留；普通单路失败能隔离；未完成任务按生命周期结束。 | 收拢重复异常包装，明确何处负责单路失败、何处负责整批取消。 | 代码与本地验证完成 |
| C2 | 已过滤边及空拓扑的正常收尾。报告10、17a，源码已定位。 | FILTERED连接不重新进入缺路径规划；真正无任务的开局能记录完成和就绪；异常取得空结果继续按失败处理。 | 统一状态筛选入口，修正不存在的SKIPPED状态及检查点“跳阶段”注释。 | 代码与本地验证完成 |
| C3 | 粗寻路单路异常、扩廊候选与倾向恢复。报告13，源码已定位。 | 一条普通搜索异常保留其它已完成路线；取消和Error上抛；扩廊没有更优候选时恢复正确倾向；覆盖初稿已有路径的分支。 | 去重开局与共桥的结果收集逻辑，保持完成、失败与超时诊断含义准确。 | 代码与本地验证完成 |
| C4 | 路径缓存异步写、更新与删除的竞态。报告14，源码风险已定位。 | 用可控写盘顺序覆盖先登记后丢弃、同键连续更新和世界关闭；过期写入不会复活已删除路径或覆盖更新结果。 | 复用存储锁和代际机制，简化同键生命周期，保留三维键语义。 | 代码与本地验证完成 |
| C5 | 河流扩展数据故障时的村口退化路径。报告15，源码已定位，退化契约已覆盖。 | 扩展查询故障仍可按有效原版地形尝试接岸；实际水域继续检查；未知数据、真实湿口与无候选分别记录。 | 统一Streams消费方对不可用和未知的解释，纠正承诺退化而消费方直接无解的注释。 | 代码与本地验证完成 |
| C6 | 共用未知端点高度的重复实现。报告维护建议，生产顺序已核对。 | 明确SharedEndpointPathReuse与preplanUnknownEndpointHeights的实际消费者和调用次序后，保留一套正确协商；覆盖高低两侧来路。 | 删除已被替代的逻辑及相反的min/max注释，保留有意义的共用路尾处理。 | 代码与本地验证完成 |

## 第四批　施工、补建与重进形成闭环

| 编号 | 任务与来源 | 完成条件 | 随批整理 | 状态 |
| --- | --- | --- | --- | --- |
| D1 | DEFERRED与预算未触达的调度区别。报告6，源码风险已定位。 | 混合边界等待块与可施工块时，就绪块持续前进；等待块保留资格并能在条件变化后重入；用实际调用次数验证重复尝试下降。 | 统一“已尝试、等待依赖、未轮到、已结案”的表达，清理旧放弃次数注释。 | 代码与本地验证完成 |
| D2 | 新增道路所有影响块的延迟补建。报告7，源码已定位。 | 一条跨20个已生成区块的新路，在单次预算8块后仍有后续补建；覆盖未加载、重新加载、旧空标记和替换道路。 | 明确存储变化通知与队列入队的责任，复用现有加载筛选、预算和公平轮转。 | 代码与本地验证完成 |
| D3 | 隧道拒建、缺口和完工账的完整原因链。报告疑点及原施工待办。 | blocked但无原因的可达分支得到明确处理；暂时缺块可重试；真实缺口与未施工按实际状态记录；旧target_y缺失记录仍可读取。 | 删除重复认领和互相矛盾的完成表述，让规划、落盘、区块完工、整路通行各有准确含义。 | 代码与本地验证完成 |

## 第五批　收拢代码职责与文档结构

| 编号 | 范围 | 完成条件与处理方式 | 状态 |
| --- | --- | --- | --- |
| E1 | 导入、常量、空行及内部死代码 | 清理拆分残留的未用导入、重复静态导入和RouteRefinementOps双倍空行；逐个核对废弃常量、恒假分支与零调用内部方法。公开方法检查外部模组、反射与Mixin契约后处理。记录实际净减行数。 | 本轮代码整理完成 |
| E2 | 静态导入与状态归属 | 先显式展示跨类调用，再按世界、批次、单路归属迁移共享可变状态，分别提交。覆盖InitialGenManager、RoadPlanningService、Road及RoadGenerationService四组协作类。状态迁移核对取消、重入和跨世界释放。 | 本轮代码整理完成 |
| E3 | 开局与运行期的共同最终处理 | 在A、B批明确几何、回退和提交契约后，合并相同规则与相同顺序，保留必要入口差异；用两种正式入口验证。提取类或方法以减少重复决策和调用跳转为依据。 | 本轮代码整理完成 |
| E4 | 包依赖、客户端边界及命名 | 逐条核查generation、planning、pathlogic之间循环及核心包引用client的实际加载行为；按职责移动实现或建立必要边界。核对InitialPlanWaiter和两个BridgeSegmentPlanner的命名及外部引用，选用表达实际职责的名称。 | 本轮代码整理完成 |
| E5 | 共用工具及默认路径成本 | 根据编码范围、层级、Y语义和符号处理分别核对XZ键；合并真正相同的坐标和耗时函数。排查无消费者的缓存与重复整路扫描，以调用次数和阶段耗时说明收益。 | 本轮代码整理完成 |
| E6 | 实验、观测与DP代码的去留 | 为每个开关和类列出运行入口、消费者、维护成本及仍依赖它的能力，再决定保留、迁移或删除。默认关闭作为调查线索；可静态证明的孤立死代码正常清理，需要路线对比的部分接F1。 | 本轮代码整理完成 |
| E7 | 文件与方法的职责大小 | 按求坡、合并、存储提交、施工等实际责任调整边界，复用已有类型。核对拆分后访问范围、调用深度和包循环；现有架构守卫随真实依赖减少更新基线。 | 本轮代码整理完成 |
| E8 | 全仓注释与日志 | 按下节标准检查文件头、package-info、类与方法注释，先随功能批修正触及文件，末尾再扫描残留失实描述。日志保留实际拒绝原因和可追踪字段，减少同一事件重复记录。 | 本轮代码整理完成 |
| E9 | 当前文档与历史记录 | 本次已完成TASKS与HANDOFF重排、原文归档及链接检查。后续每批更新任务状态和当前基线，详细经过归入提交或历史记录，核对旧链接与证据路径。 | 本轮代码整理完成 |

目标职责以现有包为起点。

- generation拥有开局与运行期调度、单路和批次生命周期。
- planning拥有拓扑、选线、端点协商和待生成路径。
- pathlogic拥有定稿高度、物理跨度与施工规则，明确世界读取与纯计算边界。
- persistence拥有存储事务、索引及提交结果，向施工发布实际变化。
- worldgen/road与施工入口拥有区块计划、落块、补建和结案。
- client拥有显示与交互，api及适配层拥有真实跨模组契约。

按这组职责核对现有调用方向和数据归属后再决定具体文件移动。

## 注释与文档标准

- 全量项目自有代码注释使用中文，覆盖生产代码、测试和脚本。API名称、类型名、Javadoc标签及必要技术标识保持原样，版权和许可证原文保留。文件头简述实际职责，方法注释说明调用契约、失败结果、取消传播、线程要求和存储副作用。
- 行内注释解释为什么需要这个判断、顺序或约束，保留难以从代码推出的业务原因。
- 修正“纯搬迁、逻辑未改”“原稿已验过”“所有路径都保证”等缺少当前调用链依据的描述。状态名称、先后顺序与返回值对齐代码。
- 版本流水账、具体排查过程与历史坐标证据放入提交记录或历史文档。当前HANDOFF保留当前基线、入口、限制和必要证据索引。
- 保留真实存档兼容、数据不变量、半格与整格许可、保护缺口及并发一致性的说明。
- 生产Java、注释和空行分别统计，功能精简与格式变化分别说明。保持正常排版、清晰命名和可读控制流。

## 五项疑点的复核结论

- Q1已排除，真实寻路测试覆盖最近粗格受阻时从外侧粗格接入，以及移除合法接边后的无解反例。
- Q2已修复，暂时选中借道支路不再提前移除原失败边，保留原边局修与连通补救资格。
- Q3已修复，safeGenerate的提前退出释放本次PROCESSED占位。旧动态规划入口无生产调用，其占位及专用测试已在独立审核后移除。
- Q4已排除，手绘入口不提供自动改型回调，末次角色准备保持道路高程与跨度。既有水域检查使用玩家意图应用后的数据。
- Q5实机待确认，默认旧式模式的极端山地折返、共列与整路通行仍归F1。

## 第六批　整路、性能与整包行为确认

- F1，用户恢复隔离服后，以本轮实际冻结成品检查E17、E1、E18、1056及岩浆线。记录首个实际断点、坡道、完整路幅、桥头、洞口和缺口，分别判定规划、落盘、区块完成与整路通行。
- F2，保留原统一16路同种子新旧对拍与阶段性能任务，核对工程量、摆动和多余折返；统计开局、精采、合并、补建和完整tick，使用可比较的输入与运行起点。
- F3，客户端和旧档回归覆盖手绘恢复、H地图、多存档隔离、跨块倒序与重复补建。核对河流、长城、道路就绪的实际调用顺序，以及缺少长城、巨树保护等整包组合。
- F4，保护缺口、岩浆、受阻洞口与借道主路改动沿用历史实块用例，并用当前计划和实际几何重新确认。历史局部通过与重铺证据保留其原有适用范围。

## 当前代码进展

- A至D批已完成第一轮实现与本地验证，仍按各行条件继续检查边界。施工修复保留高程，末次接坡恢复两端锁高，海桥转洞更新掩码，改线刷新走廊快照。
- 批量合并先精修再改道，失配依赖恢复独立原路。运行期合并候选不提前写主路，主次路按主路快照一起提交。入库返回实际道路指纹，连接状态采用二维所有者边界。
- 普通单路异常继续交付其它路线，取消、中断和致命错误贯穿主要入口。未知端点采样失败不再伪造0高度，重复的粗稿协商和仅供测试的旧代价实现已移除。
- 补建区分依赖等待和预算未触达，新增道路全部影响块入队。隧道拒建携带原因，灯位缓存按道路版本及净空隔离，恒定批准状态已移除。
- E批本轮代码整理完成。拆出结构收尾、施工修复收尾、运行期合并提交、主次路依赖、端点接近段汇总与按世界保护缺口提示。开局编排由InitialRoadGenerationCoordinator承担，InitialPlanWaiter保留兼容入口。跨类静态调用显式标出归属，移除无引用灯笼回退类、重复高度窗口及恒定批准状态。
- Q1已有BandPathfinderCorridorTest真实寻路覆盖村口最近粗格受阻、外侧粗格可接入，以及缩去合法接边后应无解的反例，保留现有精确村界禁行。Q2保留未发布借道的原边局修资格，Q3清理提前退出的占位，Q4经调用契约核对排除，手绘入口不给自动改型回调，末次角色准备不改道路高程或跨度，不增加恒假的重复复验。Q5继续保留实机未确认范围。

## 0.9.320结构与注释整理记录

- Road保留单路入口与阶段顺序，RoadStructureFinalizer处理结构碰撞、局部绕行与原走廊恢复，ConstructionRepairFinalizer处理修复后的高程和跨度收尾。
- RuntimeRoadJunction持有单次运行期候选，NetworkJunctionDependencies检查最终保留的主次路几何，RoadChunkStore负责原子发布。PlanningWorkState按世界持有实际局部修复使用的保护缺口提示。
- 共用高程整理继续使用RoadPlanConsistencyService。开局和运行期各自保留批次交付及重试职责。BridgeSegmentPlanner与BridgeSegmentPlannerNew分别承担程序化桥与模板桥路径，名称保留现有调用兼容。
- DP由显式求解模式进入，AB由观测入口进入，冻结对照实现由测试和探针消费，均按实际消费者保留。默认旧式路径移除无消费者的DP预克隆，实机耗时收益尚未测量。
- 注释参照Fabric API的CONTRIBUTING与Caffeine的LocalCache契约组织方式，说明职责、线程、输入输出和失败副作用。正文统一中文，类型名、标签、技术标识与必要测试字符串保留。修正错位Javadoc、重复英文尾注、失实版本承诺和过时行号说明。
- 生产Java由770份变为777份。JDK词法统计的有效代码从112044行变为110835行，净减1209行，其中导入净减1401行，其余有效代码净增192行。纯注释行净减3817行，物理行净减5204行。统计以build/source-metrics-09320.json为准。
- 中文说明扫描覆盖common、fabric、脚本及OpenCL内核。777份生产Java的3425份附着Javadoc均有中文正文，未发现独立英文说明。OpenCL仅翻译注释，代码词元与旧稿一致，资源摘要在旧版契约清单中明确登记。
- 本地证据包括2570项离线回归、89项GameTest、26项Python测试、25份独立API文件与82份资源契约检查。最终JAR通过独立API验包。

## 独立审核补充

2026年12月8日按用户要求进行了三路独立只读审查，分别检查结构职责、注释语义及正确性。主代理逐项对照正式调用链复核，并回查修改后的关键规则。本次重点审查覆盖开局与运行期编排、高程、合并、缓存、隧道及存储发布，尚未逐条完成全仓注释的语义复核。

本轮发现并处理以下事项，发布版本为0.9.321。2573项离线回归、89项GameTest、26项Python测试和完整构建通过，日志为build/verification-09321.log。生产有效代码再净减163行，其中导入净减14行。最终源提交、冻结JAR与摘要见HANDOFF及build/validation321/release.json。

| 范围 | 经复核的问题 | 处理与证据 |
| --- | --- | --- |
| 借道连续性 | 存在显式路口时只查接点，漏掉已由主路承担施工的借道中段。主路中段缺口会被放行。 | 对实际借道中段逐站检查，各路口窗口继续允许接坡。缺口反例在修复前失败，恢复独立路线与宽接坡正例同时覆盖。 |
| 取消传播 | DP采样和求解、两处沿路内容兜底会将取消降为普通失败。 | 复用TaskFailures。三项DP取消及致命错误回归在旧代码失败，保留普通采样与求解异常的既有恢复。 |
| 旧档主洞接驳 | 运行期主洞降高前可能没有该存档主路自己的结构快照，合并因此退回独立路。 | 主路实际变化且启用结构避让时，按持久所有者及完整站序准备自身快照，再执行既有校验和原子提交。 |
| 配置语义 | 关闭坡限时，旧式链末尾仍运行两处通用限坡。 | 两处遵循slopeLimitEnabled，独立桥水、结构入口和隧道工序仍按其契约执行。普通路面反例在修复前失败。 |
| 结构死链 | planAroundPlayerLegacy仅与内部辅助方法互相引用，上一轮新增占位只服务于此死链。 | 删除旧入口、专用占位、三项孤立测试及已无调用的地图广播桥。公开planAroundPlayer继续进入IdleRoadGenerationService，实际保护缺口提示保留。关联模组与资源均已核对。 |
| 注释质量 | 止水被写成堵洞、桥隧DP被写成全类纯观测、拓扑保证几何不交叉、跨度整理被写成不改高、诊断视图被称为唯一不可变权威。 | 按实现改写文件头、类和方法契约，明确观测与回写开关、局部修坡、数据所有权及真实消费者。修订另经独立回查。 |
| 其它精简 | 旧搜索容差常量仅为保留历史而占代码，GradeOptimizer把隧道锚点职责混写为求坡边界。 | 移除无引用常量，按真实算法与消费者整理说明。 |

三路审查的初步意见均经过复核。非零Y候补身份风险因生产候补已显式压平而排除，主路误用次路快照的初报也已撤回，实际问题是旧档主路快照未准备。缓存提交拒绝计数缺少当前生产触发依据，本轮未据此新增恢复分支。

上一轮“代码已完成”的判断应限定为当时任务范围，不能用中文检查通过或回归数量替代注释准确性及剩余缺陷审查。独立审核是本轮实际质量工作的组成部分。

## 每批交付记录

- 对功能缺陷补足现有测试未覆盖的具体反例，通过正式入口或生产端口复现，再修复。纯导入、空行和注释整理按影响范围检查。
- 运行相关回归及必要完整任务，记录本次日志与真实结果。当前完整入口为:common:roadJUnitRegressionSuite、:fabric:runGametest、:fabric:build，机器命令见HANDOFF。
- 记录修改前后生产有效代码、注释、空行、文件数及实际依赖变化，解释新增必要代码与删除重复逻辑的来源。
- 小提交按实际范围描述，更新本清单与HANDOFF。行为版本核对源码、成品与冻结副本摘要，推送后确认本地和远端一致。
- 只有行为证据覆盖的条目标记完成，尚待实机的任务持续保留明确状态。
