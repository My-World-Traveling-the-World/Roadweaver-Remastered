# RoadWeaver 当前交接

更新于北京时间 2026 年 12 月 16 日。Minecraft 1.21.1，Fabric，开发版本 `0.9.321`。本批从 `55d05f84` 继续，审查修复、离线回放及开发包见[验证与产物](#验证与产物)。

## 当前安排

**主世界道路以平缓、连通和可施工为先，允许绕行。隔离服和 R7 保持暂停。** [任务清单](TASKS.md#当前剩余任务与推进顺序)保留两份审查的原编号及当前处理状态。

### 自动路回环与存档复核

- 自动粗稿在同一三维坐标折返时可直接消去重复段。工程跨度分隔两侧的普通路，跨格接缝仍检查整幅旱地。短接求坡失败可恢复原稿。默认地形五组通过。
- `extreme` 的两端区块无结构起点或引用，主世界结构表与出生点均未选中这两个坐标。撤销此前误列的村口调查，保留人工锁高负例。五条固定路线最长 991 步，高差 1199 格。详见 [J8 原档核对](docs/J8-存档地形同输入对照-20261211.md#原档选点与短回环复核)。
- 重新评分结果见 `build/j8-loop-{west,east,lake,extreme}.json`。west、east、lake 新版重跑 15 份 NBT 全部与前批一致。读回旧版最终高程后，east 五条起点低 3 格，lake 梯度路线起点低 10 格。后续复跑使用带建造范围的地形来源。

### 独立审查第二批

- 自动路线出现同层短回环时，先在单位站序折叠后重试求坡，若再失败则把原站号交还局修。桥头试算隧道时从桥面下界反推引道，局部修高优先满足长坡，短接缝仍可回退。末次路幅改线后重跑水域处理。
- 河流和长城异步预热期间保留首次规划，同区重入保留阶段和计数。撤销手绘待建边时同步取消两类队列并清草稿。主路发生变化时，在存储锁内终止使用旧主路的批次提交。旧世界关闭后拒绝重开其分片。
- 灯和桥岸牌按落块时的区块道路占地、巨树与保护范围判定。客户端保留跨包折线归属，按维度更新主世界地图。手绘预览使用本地已加载区块。

### A58–A72 前批结果

- **开局与续建**　初始规划先选出生点到首村的走廊，旧稿只查本批选中的边。远端待建连接保留在连接表，新边随拓扑发布。`COARSE_CORRIDOR` 的首轮补稿按 256 格起步，扩搜恢复至 640 格，距离、配置及共桥范围同样参与分组。16 条间隔 512 格的平行路缺一稿时，首批求解 1 条，扩搜恢复 16 条。
- **重复求解和采样**　首稿生成到精修之间，`DeferredRouteBatch` 只交接一次。配置、地形瓦片、草稿版本、保护范围、河流证据或村口锁点改变时重新复核。`initial refinement batch scheduled` 中 `connections=0` 且 `retained` 等于本批条数时整批沿用。480 格平地首稿加复核中位 692.175 → 343.439 毫秒。精确预取改用复核后的路线，局修在同窗复用完整地形，水域终验直接使用本批高度。
- **旧档和地图**　单边状态按三维端点索引更新。扫描元数据复用连接快照。已撤销的旧手绘记录在读档时按现有边裁剪，下一次写入时保存。运行时和开局批量改线重合时，地图使用存档实际保留的状态。四份旧档副本共 251 个模拟补路候选全部保留。
- **施工与客户端**　回填按装饰件切片，恢复时复查当前计划。模板桥仅写变化的方块，护栏仍按邻接状态更新。隧道施工按帧复用跨度，连接和道路增量按批发送。客户端合并同刻的视口失效，按需读取整图。单个桥站、洞身断面、装饰件和刻末写盘仍可能单独超预算。

测量条件和复查方法见 [J8](docs/J8-存档地形同输入对照-20261211.md#2026年12月15日预热复核与施工开销)。代码量、中文检查及包依赖见 [J9](docs/J9-逐文件整理清单.md)。下一轮实机待办见 [R7](TASKS.md#r7实机待办)。

### 预热与施工计时

`INITIAL-WARMUP` 从本次主世界开局开始累计，重进后重新起算。`planned` 表示读取待办并交给道路生成，`spawn_ready` 仅在首村提前放行且有后台余路时出现，`network_saved` 表示整网分片刷新并写入完成检查点，`aborted` 单列中止。各时点共用同一起点。整网耗时包含后台排队和退避，实际可走时间需另查区块施工及铺面。

`INITIAL-BATCH` 记录进入生成并完成落盘准备的批次。`background` 区分前台和续建，`prepareUs` 含补稿、保护过滤及河流预热，`originalUs` 含复核、精采与原路生成，`repairUs` 含借道、局修、补边与结算，`persistUs` 含写入和路旁内容准备。批次结束后仍有连接状态提交、地图发布和施工排队。`routes` 按每批实际进入生成的原路计数，重复尝试会重复计入。

运行 `python scripts/evidence/summarize_backfill_timings.py <日志文件>`，每个文件对应一次场景，分位数单位是微秒。阶段耗时与累计时间分别读取。截断及未知标记值计入 `malformed`，出现异常记录时脚本以非零状态退出。

### A53–A57 的前批结果

- **大档写入**　修改一条连接状态时，结构位置、来源和其余连接页可复用。1 万处结构加 200 条连接的中位耗时为 2.565 毫秒，1 万条连接为 6.484 毫秒。连续在表中插入 32 条，原有 3 页扩到 4 页。直接删边与手绘归属一起写回，中断后自动补路沿用自动规划。
- **缺稿与预热**　`COARSE_CORRIDOR` 按实际旧稿和缺稿的最大搜索范围分组。两遍求解共用分组，复核时检查配置、草稿版本、建筑、巨树、水文证据和村口锁点。任务列表或复用条件变化时恢复整批求解。日志 `initial refinement batch scheduled` 中 `connections` 是本遍求解条数，`retained` 是沿用的草稿数。`FULL_REGION` 仍按整区精采，`LEGACY_DIRECT` 逐路直搜。
- **调度与铺面**　预热、续建和手绘优先级读取同版活动连接，补边、借道和终态核对使用完整表。查稿指纹仅在同一轮复用。四份旧档副本核对了 251 个候选，首村仍以实际铺面和层高判通。压力样本与历史样本分列在 [J8 对照](docs/J8-存档地形同输入对照-20261211.md#2026年12月15日大档写入与缺稿补算)。

### 存档迁移与恢复

旧版内联 `state.json` 可直接读取。下次实际写盘时，结构信息、位置或来源任一达到 256 条即分离结构表，连接超过 512 条则分页。对应目录是主世界的 `data/roadweaver/persistence/structures/minecraft_overworld/`。结构表与连接页各自交替写入两个槽位，主文件最后原子替换。重开时按主文件的文件名、页顺序和 SHA-256 加载，命中缺页或摘要错误时暂停覆盖并重试。另一个槽位可能含中断前尚未提交的内容。

备份或搬迁时保留完整目录，包括 `state.json.structures-*.json` 和 `state.json.connections-*.json`。早于 A53 的开发包只识别内联表，同为 `0.9.321` 的旧包也有此限制。回退这类旧包要配套恢复迁移前的存档备份。首次迁移写出全部新页，后续原端点单条更新只重写一页和主文件。中断遗留的备用页在下一次需要写该槽时重建。

### A45–A52 的前批结果

- **补路与首村**　旧路可能在标记完成后才出现施工缺口。`PublishedPavement` 以当前分片、出生点高度和村界入口核对可走的铺面。规划视图只在本轮标记失去依据的连接。排除已完成边所覆盖的补路前，再核对实际连通。4 份历史存档中的 251 个模拟补路候选全部保留，借道主路丢失时两段绕行均可入队。
- **重进与续建**　回执按三维端点无向匹配，结算沿用当前朝向。局部计算异常让出 100 刻，独立边和远处规划区继续执行。恢复回执、连接读写或线程池异常按整体退避。后台每遍筛选只在需要时解码一次手绘提交，发布时重新取当前归属。
- **写入与预热**　过滤、候补及生成结果共用一次写盘，成功后发布地图变化。内容相同的重提会替换内存请求。`LEGACY_DIRECT` 跳过粗稿查询，建筑预测只提交缺失快照。批量采样缺稿时保留整批地形范围和共桥协商。200 条自动边、32 条手绘路线的筛选中位耗时为 0.0945 毫秒。1 万处结构的模拟存档更新一条连接仍需 19.211 毫秒。见 [J8 离线对照](docs/J8-存档地形同输入对照-20261211.md#2026年12月15日补路与首村连通)。
- **施工计时**　`DEFERRED/paused=true` 表示暂停后还要续跑。`CHUNK-PHASE-TIMING` 的 `totalUs` 仅计活动耗时，汇总脚本在有 `waitUs` 时给出 `elapsedUs`。选块阶段和最终排空的结算数分别累计，避免重复计数。

### 2026-12-16 独立审查第一批修复

`64906676` 修复出生点来源、保护方块清理、施工拒建分类、粗路接坡、粗算许可死锁、瓦片超时、服务端手绘意图重建、运行期状态门控、巨树预留释放、水列净空和回放配对。第一批主回归 3361 项通过，开发包 8249454 字节，SHA-256 为 `EDE56E837BEC945A2A05DA5001C3849D1D646CB00EFDACE0804F016A9E13C418`。

### J8 存档列高回放（2026年12月16日）

冻结旧仓 `2c6547a6` 的 `LegacyProfileReplay` 已补出最终 NBT 和 `roadFile/roadSha256`；新版 `SavedRouteProfileReplay` 同步暴露同一地形文件字段。新增 `RouteParityReplay` 读取两版 `summary.json`，校验同输入、同地形、同端点、同路宽和坡档后，用同一 `RealTerrain` 对最终 NBT 计算站点、长度、累计起伏、七格峰值、统一地形代价、跨度、深切站和统一施工掩码下的未覆盖隧道计数。

四组各五条，均用存档建造范围 `[-64,2048)`、宽 5 和严格端点。west、east、lake 新版 15 条均通过，七格峰值 1/7，484 个深切站次全部入洞。旧版 15 条有最终 NBT，east 五条和 lake 的 `GRADIENT_DESCENT` 为 `validation=ok` 且 `endpointValid=false`。extreme 两版各五条均拒绝。20 对中仅 9 对可计算差值。

`build/j8-audit22-range-{west,east,lake,extreme}.json` 使用各版配置快照、两份内置桥模板和石、水、空气列。普通路挖方、填方、空气净空与桥墩扫描分别统计。原始输入、结果及省略的实机环节见 [J8](docs/J8-存档地形同输入对照-20261211.md#2026年12月16日存档列高回放)。

**下一步**　R7 恢复后，用同种子、同线程配置分别测量大档首次迁移、冷启动进服、首路实际通行和整网落盘时间。检查密集共桥、后台续建中断重进与手绘接管，按完整刻复查单站、装饰和刻末写盘的耗时尖峰。整轮提速 20 倍仍待实测。

**按需诊断**　`-Droadweaver.draftTimings=true` 输出各路首次求解、复用原因及补采数，`-Droadweaver.structureStartTimings=true` 输出分结构集解析量和耗时。`-Droadweaver.serverTickTimings=on` 记录每 200 刻和停服尾窗的 P50、P95、P99、最大耗时及严格超过 50 毫秒的刻数。`-Droadweaver.deferredChunkTimings=on`、`-Droadweaver.constructionPhaseTimings=on`、`-Droadweaver.constructionLedgerTimings=on` 分别跟踪回填、区块事务和台账写盘。`python scripts/evidence/summarize_backfill_timings.py <日志文件>` 汇总分阶段样本，`DEFERRED` 按暂停标记分组，`returned` 只表示本次施工调用正常返回。诊断开关默认关闭。

### A37、A39、A40、A44 的前批结果

- **出生点优先**　性能设置里的 `performance.spawnFirst` 默认开启，旧配置缺项时也会开启。出生点到首村的道路落库并通过连通复核后，记录 `INITIAL-SPAWN-READY`，结束进服等待。首选失败时继续尝试候补，缺少完整候选时按全批处理。关闭开关可等待整个开局路网完成规划。区块实际铺设另由施工队列完成。
- **远端续建与重进**　每次从近端选一条待建边，加上需要协商的共桥及借道边，按运行期负载续建。连接表保存剩余工作，`initial-generation/pending-roads.json` 保存分片写入与连接发布之间的回执。重进时核对指纹、自动归属和借道连通。原开局范围与已发布首村道路复核通过后，继续未完的边。整网收尾才提交覆盖并完成检查点。
- **跨刻施工**　已加载区块在完整站之间让出主线程，铺设和修补共用每刻 4 毫秒软预算、8 块上限。等待时保留手绘票据，卸载、改线或取消时释放施工状态。`CHUNK-REPLAY-TIMING` 的 `paused=true` 代表仍需续跑，区块事务的 `waitUs` 单列跨刻等待。
- **预热与通行**　三种子的结构预筛候选和部件盒归属与对照一致。历史样本的 20 条边中，首批选中 1 条。九组地形共 144 份道路 NBT、地形摘要和通过阶段与前批一致。详见[出生点优先与跨刻施工](docs/J8-存档地形同输入对照-20261211.md#2026年12月15日出生点优先与跨刻施工)。

### A35–A43 的前批结果

- A35、A36 的开局草稿带上坡差、桥隧倾向和有序缺片。两村口中一处超时，复核只重搜该处。新增或变更的保护、水文、地形和村口高程仍会触发重算。A37 合并重复结构起点请求，按原版随机散布实际范围排除无交集单元。三个种子的 476 个起点、15379 个部件盒及归属与强制重算一致。
- A38 的两档 40 条粗路逐点相同。两轮交替测量中，粗搜批次耗时降约 9%～12%，调用线程分配量降 79%～80%。A41 的高山搜索复用邻列计算，精采预取按列均分。九组地形、八档宽度和两个方向的 144 份道路 NBT 与前批逐份相同。数据与实验范围见[预热与施工对照](docs/J8-存档地形同输入对照-20261211.md#2026年12月15日预热与施工对照)。
- A39 将主世界自动回填、手绘、玩家附近和延迟队列纳入同一刻的 4 毫秒软预算与 8 块上限。等待依赖或预算的手绘区块保留票据。施工台账刻末合并写，失败后每 20 刻重试。A40 批量提交初始就绪覆盖，49 区写盘中位数从 61.56 降至 1.50 毫秒。A42 在已迁移旧档副本中修一片只写一片，19 条道路与 2039 份分片复读通过。
- A43 合并全幅涉水、端点扫描和村庄模板落位逻辑。生产 Java 共 107717 有效行，净增 268 行。中文注释、依赖与方法规模见 [J9](docs/J9-逐文件整理清单.md)。

### A20–A34 的前批结果

- A23 的九组地形、八档路宽、两个方向由 126/144 提升至 144/144。`FillBridgeExtender` 与施工共用逐列铺面高度，补齐九格宽外肩及十五格宽洞口前的短跨。河岸同站锁高时，`EndpointProfileOps` 可收回旱岸端头触水的外肩，保留中心及相邻一圈，再按原端点复算桥涵。
- `MountainApproachBend` 在局部接坡里程不足时尝试向外折返。种子 `9282026` 两端相差 18 格，八档双向均以 127 站接通。平台修复按远端实际缺口补高，锁高挡住平台时可按实际铺装归属调整位置。覆土不足保留原冲突。雪山正向 13、15 格宽原首轮起伏 34 格且失败，现均以 22 格通过。十五格宽比此前成功的局修多起伏 2 格，七格窗峰值均为 1/7。
- A20 保留平原和山地默认填方 2、1 格。A21、A24–A26 复用单次几何验收、跨度提取和同批精采，方窗与真实铺面一次遍历。A22 保留规划中断、取消和致命错误。A27 分段拟合对照未改善通行，取消替换。A28 的八档施工分配量和对照指令见[全路宽回放](docs/J8-存档地形同输入对照-20261211.md#2026年12月14日全路宽回放)。
- A30、A31、A33、A34 将开局事件移至 `InitialGenerationEvents`，生产双向包依赖由 23 对降至 22 对。复核 24 个超八参公开入口，统一模板桥、诊断约束和端点处理，核对中文注释。见[文件和依赖清单](docs/J9-逐文件整理清单.md)。

**交接事项**　九组回放使用存档列高和空建筑快照。另从同种子 `server-natural-09219` 补 2048 列做对照，32 份道路哈希与原地形一致。外围区块 `(63,26)`、`(66,26)` 仅有 `carvers` 阶段数据，待有完整高度图再补。R7 恢复后检查超宽路岸口、回头弯、洞口、建筑边界更新及真实分块施工，见[实机清单](TASKS.md#r7实机待办)。

### 前批记录

1. 已取消普通修坡、绕建筑、绕湖和绕河候选仅因距离被否决的条件。陆路绕远时先尝试混合路线，失败后再验收已找到的陆路。搜索仍有时间、状态和距离预算。默认使用 LEGACY。DP 可通过 `-Droadweaver.profileSolver=dp` 选择。
2. 旧路接驳使用定稿站高，优先接到岸上。已修复平地短折返和单站水域遗漏。预设刷新只补缺失文件，结构查询结果不确定时允许重试。
3. 从 `dbdf2e35` 继续，已处理双路发布后取消、分层判定、单路接旧路和跨度裁切。去掉两处额外施工超过 17 格的硬拒绝，近端接入检查实际铺面和站高。退距与定稿统一至少五站，受阻时可收窄村道外肩。宽路铺面去重后仍检查局部新增反坡。
4. 从 `f42da0e7` 继续，手绘桥隧覆盖旧涵洞时按区间裁切，端点漂移按最近层定位。局部拼接优先取窗口两端，明确长坡冲突仍未解决时，开局在原半径内按逐格网格再试一次。远端窄口复用已采地形加密平面网格。
5. 从 `171a23e6` 继续。区块借道要求同层且有实际公共铺面列，多路同时失去借道主人时由首条收回。共桥按实际施工完成站点跳过重复甲板。软障碍衰减按 3 个方块换算。粗搜、生成和重建各自固定配置，并行修坡继承调用方快照。
6. 从 `9a441eef` 继续。堡垒村西路两处岩浆侧邻已能保留隔挡并铺通中线，第 281 站半砖复核见下。高山跨站锁高冲突可逐格沿坡绕行，已通过该样本。借道供路终验前保留局修原线或较优缺口稿，建筑局修失败可继续尝试路网补边，玩家删除和手绘边排除。随后核对出生点、原边落盘、粗稿缓存重提及施工配置读取时点。

7. 从 `efc0e491` 继续。粗搜按路宽计入边缘障碍、水和落差。先按纵坡可达高度保留短山脊，再按铺面插值高度与原地形逐列确定隧道。10 格可明挖，超过 10 格的深切站保留洞顶，合路改高后补做跨度分类。旧西路内存补铺从远端到 412、村口到 425。

8. 从 `5ffe3fc0` 继续。第 407～429 站下穿岩浆，内存补铺四站后西路贯通。生产定稿按已加载流体先试缓坡下穿，失败再绕行。邻水和群系缓存已限容，草稿指纹升至 `v24`，旧草稿需重算。地图帧及删除键计数已复现超限，见清单 A09。

9. 从 `e60ed6af` 继续。改接时按铺面列和高度核对出生点、村界入口及原路两端，供路裁短或失主时恢复可用原边。西路联合规划保留独立下穿段，浅层岩浆可抬坡，横移后统一求坡并锁住桥头引道。地图快照和增量按字节及计数拆包，粗地形瓦片按生成器和版本隔离。下一步核对高山反向接坡、多窗口接边及全流程开销。

10. 从 `351c26eb` 继续。高山逐格寻路原始折线正反一致，定稿阶段的短反坡才是额外起伏的来源。短峰谷逐段检查，跨窗口接点按原标高投影，窄口短斜线逐列查障。洞壳构造复用洞内列索引。后续补原河岸缺失区块、独立高山样本和冷缓存统计。

11. 从 `a2d5893d` 继续。局修全部切片搜空时，跨站锁高或可定位坡窗保留本批底稿，逐格重试一次。盘山折返按路宽和接坡所需长度选择避让代价。逐格干地控制点被松弛拉下陡坎时沿原折线落站。按路宽绑定局修配置后，三个独立种子 18 组通过 16 组。下一步查 `20261213` 七格宽的第 57 站和反向第 13 站，见[高山与河岸](docs/J8-存档地形同输入对照-20261211.md#独立高山与原河岸)。原河岸缺列已从光照初始化区块读取。逐列热缓存转按块补采减少 33 个区块，详见[精采对照](docs/J8-存档地形同输入对照-20261211.md#精采请求与冷缓存)。

12. 从 `839f22ce` 继续。种子 `20261213` 七格宽端点坡窗失败后，逐格重搜用整幅最低精采列估算填方，向山内移线，避免同一处深填重复加价。两向各 94 站，长 100.042 格，最大七格窗口坡度 1/7。

13. 从 `56744c88` 继续。`TargetProfileRepair` 在洞内先削短峰，再按覆土、锁高和坡限平整短谷。局部整格接坡只影响相应路段。七格宽两向起伏由 20、18 降至 10、10 格。`PathPostProcessor` 比较同高宽路拉直前后的路肩，保留能避开陡坎的内移。见[高山与河岸](docs/J8-存档地形同输入对照-20261211.md#独立高山与原河岸)。

14. `HistoricalFootprintReplayTest` 使用五份[历史原路](docs/J8-存档地形同输入对照-20261211.md#旧路原始快照与接坡)。`0.9.312` 的 E17、E18、1056 已补齐原路精采列，旧铺面确实侵入另一站的净空。三路按原站序、桥位与现行坡限仍无法接回高端。
15. `ProfileSurfaceRepair` 为远端缺口单独在高处开窗，近端旱谷绕行预算至少覆盖窗口直径。`PinnedMountainDetour` 按缺口尝试折返，`TargetYComputation` 用候选站高参与旧式末次投影。早期 [1056 山腰折返](docs/J8-存档地形同输入对照-20261211.md#1056-山腰折返) 的 1616 站方案通过地形检查，加入村口建筑后已作为保护冲突反例保留。
16. 从 `4d63ab87` 继续。`MountainApproachProfile` 负责全幅地形和折返接坡，`MountainCrossing` 比较正交桥位。[三条历史路线改线回放](docs/J8-存档地形同输入对照-20261211.md#三条历史路线改线回放) 共 18/18 通过，1056 从外侧接入后为 1696 站。村口结构和旧路使用存档样本，分块施工与实际通行待 R7。
17. 初次扩大 LEGACY 自动路恢复范围时，短接坡提前进入远端采样，旧存档回放出现缺列或 `RandomState` 为空。`ProfileRecoverySession` 现仅对同一局修窗口无法覆盖的端点锁高提前改线。短接坡和坡度窗口冲突仍将原始见证交给外层逐格拼接。`IndependentPlatformContinuationTest` 覆盖首轮分流和改线后连续修复两处独立平台。

18. A10 允许对端锁高启动山腰接坡。A11 按 `PathPostProcessor.rasterizeStations` 的真实铺面识别水体与缺采，排除方窗边角误拒，并让湿桥面维持 65 以上、干燥岸端可接至 64。A12 生产入口和历史回放共用 `MountainDetourCandidateFilter`。A13 末次定高按候选范围取平原或山地填方预算。A14 在一次折返搜索内复用成功精采结果，缺列仍可重采。E17、E18、1056 三档路宽双向回放 18/18 通过。七格宽正向采样请求由旧记录的 20802、75656、38072 降至 20609、22614、19397。
19. K5 将配置项类别、层级与状态交给 `ConfigGroup`，七处列表绘制共用 `RoadWeaverSelectionList.Row`。超八参公开方法剩 24 个。`PathfinderFactory` 迁入 `solverbridge`，路口提交由 Fabric 绑定地图同步，双向包依赖剩 23 对。内部旧工厂的直接调用者需更新包名或改用 `ConfigKey` 构造器。197 项配置的字段、顺序、类型、默认值、范围、单位、分组和状态逐项一致。调整了局部修坡、AUTO 桥隧选择及山地绕行的文字说明。
20. 山地接坡首轮方窗接不上时，复用同一批地形按真实铺面和中心列复算。五格与七格宽斜路四组坑岩反例通过，同一障碍进入实际路肩时仍限制接坡。后处理曲线与原线共用本轮桥梁水深，观测取消和中断继续上抛。详见 [K5](TASKS.md#k5-结构与注释) 和 [J9](docs/J9-逐文件整理清单.md)。
21. 开局自动道路默认对内部缺口局修，按站序量取断开里程。短路用原端点接回，粗档无路时保留已拼接的路段再试逐格窗口。局修失败保留原稿并检查能否从同一网络分量补边。桥隧净空、接驳和定稿复用任务配置。详见[离线任务](TASKS.md#a15a34-离线任务)。

## 验证与产物

### 2026-12-16 自动路回环与存档复核

`build/loop-final-delivery.log` 记录全量离线回归和重新打包。主套件 3381 项、Fabric 8 项全部通过，跳过、中止和失败均为 0。GameTest 仅编译。Python 证据 28 项、契约 5 项通过，核对 25 份 API 与 82 份资源。维护文件 1428 份，最大 993 有效行。

开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8262023 字节，SHA-256 为 `C7348C7435602F8C86BBF92B23A22266AFBDCA80634D431656E692E858FBF0E4`。已核对 ZIP、版本和 `AutomaticRouteLoops.class`。

### 2026-12-16 独立审查第二批

`build/audit22-delivery.log` 记录 JDK 21、Gradle 8.8 离线构建。主套件 3379 项、Fabric 8 项通过，跳过、中止和失败均为 0。GameTest 仅编译。Python 证据 28 项、契约 5 项通过，冻结旧仓契约核对 25 份 API 和 82 份资源，1428 份维护文件最大 993 有效行。

Windows 默认执行全部共享锁测试。`build/audit22-portable.log` 记录在同一台 Windows 机器上通过 `:common:roadJUnitRegressionSuite --rerun --args=--portable` 复核分组，排除 18 项 Windows 文件共享锁测试后 3361 项通过。非 Windows 系统的实际运行待核对。

开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8261867 字节，SHA-256 为 `9CBBA24A849AA017FF49AF83CAD65FFDA4EA134A5004AC021A0562797F0EB2DE`。已核对 ZIP、`fabric.mod.json` 及主要生产类。隔离服和 R7 暂停。

### A58–A72

`build/a72-delivery.log` 记录 JDK 21 离线构建。主套件 3353 项通过，跳过、中止、失败均为 0。Fabric 8 项通过，Python 证据工具 28 项和契约工具 5 项通过。GameTest 仅编译。旧仓契约覆盖 25 份 API 和 82 份资源。1424 份维护文件最大 993 有效行。

`build/a35-review/a72-final/` 的 144 条路线与 `a57-final` 逐份比对通过阶段、道路文件 SHA-256 和地形摘要。79 条首轮、37 条局修、28 条逐格局修通过，1820 个深切站次全部进入隧道。`build/a72-archive/` 仅在副本上核对四份历史存档。

开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8245455 字节，SHA-256 为 `B8A22E63FF01E45B6C5207E246E451C9F78E6DF70460191B432DCFC2244944E7`。已核对 ZIP、模组版本、预热计时、首稿交接、精采、局修、分页、Fabric 单边更新、施工和地图批处理入口。

### A53–A57 前批

`build/a57-delivery.log` 记录 JDK 21 离线构建。主回归 3326 项通过，跳过、中止、失败均为 0。Fabric 8 项、Python 31 项通过，GameTest 仅编译。冻结旧仓契约检查通过，覆盖 25 份 API 和 82 份资源。1423 份维护文件最大 993 有效行。`build/a35-review/a57-final/` 的 144 份地形回放与前批逐份一致，1820 个深切站次全部走隧道。

该批开发包为 8224955 字节，SHA-256 为 `1A1B063A8DA9F30E5326C3AEE71C888D8E3BAB06D66552F4776D78364681D228`。已检查 ZIP、模组版本、连接页、结构合并、活动连接快照、补稿分组、路径缓存和铺面连通类。

### A45–A52 前批

`build/a52-delivery.log` 记录 JDK 21 全量离线构建。主回归 3307 项通过，跳过、中止、失败均为 0。Fabric 8 项、Python 31 项通过，GameTest 仅编译。冻结旧仓契约检查覆盖 25 份 API、82 份资源。1417 份维护文件最多 993 有效行。`build/a35-review/a52-release/` 的 144 份地形回放逐份比对通过，1820 个深切站次均有隧道。

前批开发包为 8199666 字节，SHA-256 为 `77ED1B66B1C4CFBE94C1D10B64C847DEA6C6D5A75AF691D7177293E9E5514B9B`。已核对 ZIP 完整性、版本、铺面连通、补边去重、后台退避、连接写入和批次发布类。

### A37、A39、A40、A44 前批

`build/a44-check3.log` 中的 4 项失败已修复。`InitialRouteBatch` 在创建时确定是否为后台续建，开局局修失败和原边耗尽都能计入失败数。另两项为跨包引用计数，已对照实际导入和全限定名逐项更新。该批双向依赖 22 对，当时共 349 条文件与方向记录，最新明细见 [J9](docs/J9-逐文件整理清单.md#双向包依赖的实际文件)。

`build/a44-delivery.log` 记录 JDK 21 全量离线构建。主回归 3278 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项、Python 测试 28 项通过，GameTest 仅编译。旧仓契约核对 25 份 API 和 82 份资源。1413 份维护文件最多 993 有效行。九组地形另跑 144/144 通过。

前批开发包为 8193361 字节，SHA-256 为 `5E2CF708E8C55BF149B3DE637A550223186E4E4A4BD61CC5172364BC9B92AC01`。ZIP 完整性、版本、首村与续建类、施工游标入口以及中英文配置项均已核对。

### A35–A43 前批

`build/a35-delivery.log` 记录 JDK 21 离线构建。主回归 3237 项通过，跳过、中止、失败均为 0，含三条历史路线双向三档路宽 18 组。Fabric 测试 8 项、Python 测试 28 项通过，GameTest 仅编译。旧仓契约 25 份 API 与 82 份资源通过。1409 份维护文件最多 993 有效行。首次整合的两项包依赖检查已按实际导入和全限定引用逐项核对并更新基线，生产双向依赖 22 对。

`fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8146576 字节，SHA-256 为 `7B92ABFA12C18E86A913F43ED57F6D30DA4F773E6357AB626B1C0ECFD39327C0`，ZIP 内容和新增类校验通过。开发包保存在本机构建目录。

### A20–A28、A30、A31、A33、A34

`build/a23-final.log` 记录主回归 3204 项通过，跳过、中止、失败均为 0。首次整合发现覆土失败额外重试和 E18 改高后隧道端点失配。现仅在平台受锁高限制时试铺装取高区间，并按施工跨度掩码排除固定站。修复后重跑全量通过，含三条历史路线 18 组。Fabric 测试 8 项、Python 测试 26 项通过，GameTest 仅编译。旧仓契约 25 份 API 和 82 份资源通过。源码规模检查覆盖 1409 份维护文件，最大 993 有效行。

`fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8121778 字节，SHA-256 为 `FDDB32D9A3E0EA3A9F71E40E30D1E66C3798A5EA83022E33DBE7282346567A57`，ZIP 校验通过。开发包保存在本机构建目录。

`build/a20-pinnedfinal-*` 记录原地形全宽回放，首轮 79 组、两格局修 37 组、逐格补搜 28 组。中心列无缺失，起终点均接回原高程，1820 个深切站次全有隧道。`build/a20-extendedfinal-*` 记录扩展地形对照。`build/verification-join9-a23final-*.log` 记录六组地形双向三档路宽 36/36、五条旧路线默认预算 15/15、默认对照 5/5 和堡垒村西路内存施工 1068 步。平原填方 3、4、5 格的首轮对照共通过 40/45，五组纵坡拒绝均来自斜路。

### A15–A19、A29、A32 与 K5

`build/a15-verified.log` 记录 3180 项离线回归通过，跳过、中止、失败均为 0，含 E17、E18、1056 双向三档路宽 18 组。首轮发现直线路例误加弯道断言和导入基线变化，已校正并全量复跑。Fabric 测试 8 项、Python 测试 26 项通过，GameTest 仅编译。旧仓契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8111842 字节，SHA-256 为 `43DAE2B9EA4200D567ABCE6C0E7F037CBBDC0AE1CC2BB2D06CFAAC1AAB3ED84D`。

`build/a15-probe-final.log` 记录长缺口移交、弯路里程和分层净空反例。`build/verification-join9-a15final-*.log` 记录六组地形双向三档宽度 36/36，堡垒村西路内存施工走通 1068 步。五条旧路线默认预算首轮通过 9 组，局修通过 5 组，逐格补搜通过 1 组，合计 15/15。填方上限 4、5 格的首轮对照共 20 组通过、10 组拒绝，留给 A20 对照。实机通行、补边落盘和运行期开销待 R7 复测。

`build/k5-check/verified.log` 记录 3165 项离线回归通过，跳过、中止、失败均为 0。首次构建发现配置读取检查与换行格式问题，改为通过任务快照直接读取 `bridge().minWaterDepth()`，统一 Java 源码 LF 后全量通过。Fabric 8 项、Python 26 项通过，GameTest 源码编译通过。旧仓兼容契约核对 25 份 API、82 份资源。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8103098 字节，SHA-256 为 `57EEBE2CE3F6B3EE43F9AC50B8ABD24DB33503C1B7379FEE80430A1E2E048907`。

`build/verification-join9-k5final-*.log` 记录六组地形双向三档路宽 36/36，旧五路默认预算 15/15。放大填方预算的 30 组试验有 20 组定稿、10 组求坡拒绝。堡垒村西路内存施工回放走通 1068 步。E17、E18、1056 双向三档路宽 18/18 通过。`build/k5-check/control/` 保存 C1 至 C10 单独编译的变异副本和日志，十组均由回归断言识别。`build/k5-check/search.log` 确认离线对照入口能加载迁包后的求解器。

### A10–A14 构建

`build/verification-join9-a10a14-delivery.log` 记录 3162 项离线回归通过，跳过、中止、失败均为 0。Fabric 8 项、Python 26 项通过，GameTest 仅编译。兼容契约 25 份 API 和 82 份资源通过。首次强制重跑全部依赖时 `transformProductionFabric` 失败，随后串行重跑 Fabric 测试、重映射和全量回归两次成功。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8101673 字节，SHA-256 为 `6BC3255CDE64ECA6775F2ECB727B310BE40A23E076844CEE63D11463850B1A3F`，ZIP 校验通过。

`build/verification-join9-a10a14-delivery-*.log` 记录六组地形双向三档路宽 36/36、旧五路默认预算 15/15。加大填方的 30 组首轮试验中，20 组定稿、10 组求坡拒绝。堡垒村西路联合规划在内存施工回放中走通 1068 步。`build/a10a14-metric-check/` 记录四组水列范围和填方预算对照，E17、E18 的三格和五格宽累计起伏各增加 2 格，详见[历史路线回放](docs/J8-存档地形同输入对照-20261211.md#三条历史路线改线回放)。真实树木掩码、流体变化和分块施工留给 R7。

### 前批构建

`build/verification-join9-join13-final.log` 记录 3156 项离线回归通过，跳过、中止和失败均为 0。Fabric 8 项、Python 26 项通过，GameTest 仅编译。兼容契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8097878 字节，SHA-256 为 `FF8C8B16A46A717F5147ED59CF58C6B54D234801811FFC8FE817873833E7049D`。

`build/verification-join9-join13fixed-*.log` 记录三个独立种子 18/18，09278 高山、原河岸和异种子林岸 18/18。旧五条路线默认预算 15/15。加大填方试验只看首轮，20 组定稿、10 组纵断面拒绝。堡垒村西路旧文件仍有阻挡，联合规划内存施工可走通 1068 步。`build/join11-paving.log` 记录逐列插值，`build/slope11/final.log` 记录旧线修坡，`build/history11/lateral11.log` 记录横移范围试算。

`build/verification-join9-rerun.log` 记录 3144 项离线回归全部通过，跳过、中止和失败均为 0。Fabric 8 项通过，GameTest 仅编译。兼容契约 25 份 API、82 份资源通过。前次 `verification-join9-verified.log` 中 `FmmWorkingSetTest` 模式 1 单次分配测得 5352 字节，超过 4096 字节门槛。相同代码和门槛重跑通过，保留该波动记录。

`build/verification-join9-release-*.log` 记录离线回放。五条路线三档宽度默认预算 15/15 通过，另 30 组加大填方试验中 20 组定稿、10 组纵断面拒绝。09278 高山、原河岸和异种子林岸合计 18/18 通过。三个独立种子的 CSV 重新导出后逐份散列一致。种子 `20261213` 七格宽双向仍拒绝，单组进程以 1 退出。堡垒村西路旧文件仍有阻挡，联合规划的内存施工结果可以走通 1068 步。

`839f22ce` 开发包为 8070327 字节，SHA-256 为 `E0B176EEEA85C0B2559466307DCA0A7BC84314B23721FCD51CCFED685D6EC603`。盘山代价读取统一坡限 `GradeCap`，`planning → core` 导入基线从 86 改为 87。

`build/verification-join8-final.log` 记录离线回归 3136 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 仅编译。兼容契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8065967 字节，SHA-256 为 `CE86C4F3B5C6A3312F865D0CAE1D6C66259DCC5518F9F58B53B53A46F3A34958`。

`build/verification-join8-final-*.log` 中 `peak`、`beach`、`river` 三组双向三宽路线共 18 次定稿通过。默认 15 组通过，放宽填方对照 20 组通过、10 组首轮拒绝。堡垒村原档西线仍断，内存重建消除 29 站岩浆冲突，走通 1068 步。原河岸三格宽 `river-extended` 缺区块，详见[双向接坡](docs/J8-存档地形同输入对照-20261211.md#双向接坡与窄口)。隔离服和 R7 暂停。

`build/verification-join7-final.log` 记录离线回归 3127 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 仅编译。兼容契约 25 份 API、82 份资源通过，新增地图 `PART` 接收器。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8064170 字节，SHA-256 为 `D2C626322CA7B897629ED9732202206EBFF0B24DA9CB3049F122B837574D19E4`。

`build/verification-join7-*.log` 中 `check-defaults`、`compare-fill`、`extra-terrain` 和 `village` 通过。默认三种宽度共 15 组完成定稿，额外填方试验 20 组通过、10 组首轮拒绝，独立地形 2 组通过。西路从原档扫描出 29 个岩浆冲突站，内存改铺 113 站后走通 1068 步。`strict` 对原档西线退出 1。隔离服和 R7 保持暂停。

前批 `build/verification-join6-suite.log` 记录离线回归 3099 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 仅编译。旧仓契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8035081 字节，SHA-256 为 `4937D649B2AADB92EB052FDAE99670487801347954CDE0722DA4124589EEEFA6`。

`build/verification-join6-*.log` 中 `check-defaults`、`compare-fill`、`extra-terrain`、`village` 通过。默认 15 组完成定稿，额外 30 组填方试验通过 20 组、首轮拒绝 10 组。`strict` 对原档西路退出 1。内存施工后西路 1062 步，隔离服保持暂停。

前批 `build/verification-join5-delivery.log` 记录离线回归 3087 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 仅编译。旧仓契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8027046 字节，SHA-256 为 `58BE013642DD9FB1D3BB1CB1157635EC7FDE7F847274D125628A494184D73F44`。

`build/verification-join5-d-*.log` 中 `check`、`fill`、`extra`、`village` 通过。默认 15 组均定稿，额外 30 组填方试验有 10 组首轮被拒。`strict` 因旧西路未通退出 1。隔离服保持暂停。

前批 `build/verification-join4-final.log` 记录 JDK 21、Gradle 8.8 离线回归 3074 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 仅编译。旧仓契约 25 份 API、82 份资源通过。开发包 `fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar` 为 8022535 字节，SHA-256 为 `BA413761824666B7A479EC15197A9558273381E902C88074809115904C4F79A7`。

`build/verification-join4-*.log` 中 `check`、`fill`、`extra`、`village` 均通过。`strict` 仍因原档西路未通退出 1，内存补铺另列结果。`InitialRouteWavesTest` 的四组借道备选和一组建筑补边用例先失败，修正后与借道、连通回归共 35 项通过。

上一批 `build/verification-join3-final.log` 记录 3068 项通过。开发包为 8020706 字节，SHA-256 为 `CD8BEF00847889AB9918DEC9AB78883898F7CDD86178696521174D1002A80279`。

`build/verification-join3-check-final.log`、`build/verification-join3-fill-final.log`、`build/verification-join3-village-final.log` 记录[存档对照](docs/J8-存档地形同输入对照-20261211.md)。五条路线三档宽度默认预算全部定稿，堡垒村三路村口和两条远端可达。独立检查 `verification-join3-strict.log` 和 `verification-join3-extra-final.log` 均退出 1，分别保留西路远端和高山接坡失败。实机写块与通行归 R7。

### 上一批构建与历史对照

- `171a23e6` 对应 `build/verification-join2-suite.log`，离线回归 3057 项通过，8020490 字节，SHA-256 为 `5EEF8EEA10749C2DEA642FA5869DC0A92B643B5AE43AC588197B8B0AFB485CBD`。

- 上批 `f42da0e7` 离线回归 3050 项通过，已重新打包并推送。`build/verification-f42-repack.log` 记录构建，8017107 字节，SHA-256 为 `5BDCA742F7445E37D749420D683877BCAF5CF0B9F956E6A0284B64E3BE0A830D`。同版本文件名现由本批构建使用。

- `build/verification-k-final-suite.log` 记录离线 JUnit 3023 项通过，跳过、中止、失败均为 0。Fabric 测试 8 项通过，GameTest 源码编译通过。Python 契约与证据测试 26 项通过，旧仓契约核对 25 份 API、82 份资源。
- 开发包中已核验 5 个墓碑模板、5 个物品标签、2 条进度及中英翻译。主世界玩家落脚时匹配完工路面，人工铺装路可同时达成两条进度。实际进度和施工通行归 R7。
- [存档对照](docs/J8-存档地形同输入对照-20261211.md)按生产桥深复跑 120 组，84 组定稿、36 组求坡拒绝。五条默认路线中 east 和 lake 首轮通过，west、snow、oblique 各局修一次通过。回放省略实际结构快照和写块。日志为 `build/verification-k-final-scan.log` 和 `build/verification-k-final-repair.log`。
- 平地斜路中心线超长约 0.08%。505 站的八邻接折线超长 8.23%，已达该端点的离散下界。见[斜路基线](TASKS.md#斜路基线)。
- [模板处理器对照](docs/J8-模板处理器对照-20261212.md)记录平原村接驳、山地木材与作物、海滩 36 列高差和四区块 24 种顺序。仍缺结构放置瞬间的地表、水陆与真实调度记录。
- [R7 实机范围](TASKS.md#r7实机待办)包括 E17、E1、E18、1056、岩浆线、同种子整路、实际挖填写块、旧档、客户端、实卡、关联模组及并发峰值。恢复现场资料见[历史记录](docs/archive/HANDOFF-2026-12-12.md#隔离服恢复范围)。

历史提交 `dbdf2e35` 的开发包为 8016109 字节，SHA-256 为 `D3C05F82A9A821076E6A000D1745DE3F0D080E88BAB8D4B32855C5B7A4E5AE91`。

## 当前代码入口

- `PublishedPavement` 核对已发布铺面。`ConnectionTopologyReconciler` 的带世界入口负责去重，`SpawnFirstRoutes` 调用同一套铺面检查。`InitialPlanLifecycleOps.applyBatch` 汇总变更，`StructureFileStorage` 负责编码与落盘。
- `InitialGenManager` 负责开局生命周期。`SpawnFirstRoutes` 选择首村及共用路段，`InitialRoadGenerationCoordinator` 协调预热、逐路生成、修复和发布。`InitialRoadContinuation` 在服务端刻结算远端批次，`InitialRoadReceipt` 恢复中断的提交。
- `LoadedChunkRoadBackfill` 管理同刻预算和暂停的区块。`PathFeature.LoadedReplay` 复核已加载区块及计划版本，`ConstructionTransactionCursor` 在完整站之间暂停和恢复。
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

以下命令供后续代码修改使用，依赖本机 JDK 21、Gradle 8.8 和已缓存的依赖。本批离线构建使用已缓存的依赖并附加 `--dependency-verification=off`。

```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
& 'C:\Users\18364\.gradle\wrapper\dists\gradle-8.8-bin\4u0rgm4geyrm56fyhoco0c9in\gradle-8.8\bin\gradle.bat' :fabric:test --rerun :fabric:compileGametestJava :fabric:remapJar --rerun :common:roadJUnitRegressionSuite --rerun --no-parallel --offline --console=plain --dependency-verification=off --stacktrace
python -m unittest discover -s scripts/parity -v
python -m unittest discover -s scripts/evidence -v
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api
python scripts/audit/check_source_sizes.py
```

`common:test` 依赖 `roadJUnitRegressionSuite`。`compileGametestJava` 只编译 GameTest 源码。实际运行归 R7。

## 历史索引

- [截至 6d780376 的完整交接](docs/archive/HANDOFF-2026-12-12.md)及[各批任务与验证记录](docs/archive/TASKS-2026-12-12.md)。
- [截至0.9.319的完整交接](docs/archive/HANDOFF-2026-12-07.md)保存历版根因、坐标、回传及证据摘要。
- [截至0.9.319的原任务记录](docs/archive/TASKS-2026-12-07.md)保存原任务表及未决实机范围。
