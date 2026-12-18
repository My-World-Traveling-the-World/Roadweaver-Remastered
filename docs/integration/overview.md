# 模组联动总览

RoadWeaver Remastered 作为云游四海（PlainCraft）生态中的道路规划与施工核心，通过 **外置公共契约（`PlainCraft-Worldgen-API`）** 与 **隔离兼容层** 与多种世界生成、地图及性能模组协同工作。

---

## 联动生态矩阵

| 联动模组 | 接入方式 | 已实现能力 | 当前边界 / 计划项 |
| --- | --- | --- | --- |
| **PlainCraft Worldgen API（`roadweaver_api >= 1.3.0`）** | 必需前置契约 | `RoadWeaverApi.installBackend(ApiBackendImpl.INSTANCE)` 注册后端、结构预留、生命周期监听、就绪度与跨模组负载信号 | 主包禁止内嵌 API 类（由 `separate-road-api.gradle` 校验） |
| **Streams Reflowing（河流）** | `RiverPlanApi` + `RoadStartupGate` + `RoadWeaverPathFeature` | 串行等待河流就绪；只读读取河道/走廊/湖泊规划水面；保留包名防止河流植被否决拦截路面施工 | 详细见 [世界生成协同](world-generation.md) |
| **PlainCraft Great Wall（万里长城）** | `GreatWallReadinessApi` + `WallRoadAdapter` / `GreatWallRoadGuard` | 串行等待长城预热完成；施工与最终结构校验时拦截撞墙写块、挖方、清理、桥梁、浮标与装饰 | ⚠️ **粗规划选线尚未查询墙体保护范围，城门穿行/开口协商尚未接线（`L02`）** |
| **Tan's Huge Trees（巨树）** | `RoadWeaverApi.reserveStructure` → `HugeTreeReservation` | 在树干写方块前投影树干占位列，供规划避让与施工保护；区块完工后按块释放 | — |
| **Diorama** | `DioramaBackgroundCompat`（`0.11.x+1.21/1.21.1`） | 为 H 道路地图提供只读地表俯视快照底图，不修改 Diorama 存档或标记 | 仅匹配 `0.11.x+1.21(.1)` |
| **Xaero's World Map** | `XaeroMapBackgroundRenderer`（反射兼容） | 在未启用 Diorama 底图时复用 Xaero `WorldMapSession` 绘制背景 | 失败后自动降级，不影响道路叠图 |
| **Chunky AutoGen / HyperSpeed** | `RoadLoadSignalsRegistry` → `LoadSignalBridge` | 通过多源负载信号协调并发线程、规划道数与暂停让路，Chunky 独占期释放可重建缓存 | `RuntimeLoadPolicy` 已移除旧硬编码反射兜底 |
| **OTYG / ReTerraForged / 原版植被** | Mixin（`BeardifierMixin`、`TreeFromStructureNBTFeatureMixin`、`RTFTemplateFeatureMixin` 等） | 阻止树木、大型菌类、竹子与模板树在已铺设路面及保护带生成 | 按配置 `roadAppearance.preventTreesOnRoad` 控制 |

---

## 延伸阅读

- [依赖与版本契约](dependencies.md)
- [模组兼容性说明](compatibility.md)
- [世界生成与串行协调机制](world-generation.md)
- [公共 API 说明](../api/README.md)
