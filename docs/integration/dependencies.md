# 依赖与版本契约

本文档记录 `fabric.mod.json`、`build.gradle`、`common/build.gradle` 与 `fabric/build.gradle` 中声明的运行期与编译期契约。

---

## 1. 运行期依赖（`fabric.mod.json`）

### 必需依赖（`depends`）

| 模组 ID | 版本要求 | 来源说明 |
| --- | --- | --- |
| `roadweaver_api` | `>=1.3.0` | **独立外置前置**：`PlainCraft-Worldgen-API`，必须单独安装在 `mods/`。 |
| `fabricloader` | `>=0.16.10` | 开发基线为 `0.16.14`。 |
| `minecraft` | `~1.21.1` | 严格面向 Minecraft `1.21.1`。 |
| `java` | `>=21` | 使用 Java 21 工具链编译与运行。 |
| `fabric-api` | `*` | 开发基线为 `0.104.0+1.21.1`。 |
| `cloth-config2` | `*` | 开发基线为 `15.0.130`，已通过 `fabric/build.gradle` 的 `include` 打包内嵌。 |

> `architectury-fabric`（`13.0.6`）同样已通过 `include` 内嵌在正式 Fabric 产物中。

### 建议安装（`suggests`）

| 模组 ID | 版本建议 | 说明 |
| --- | --- | --- |
| `diorama` | `0.11.0+1.21-1.21.1` | 客户端俯视地图底图快照支持。 |
| `sereneseasons` | `*` | 兼容建议（历史元数据保留）。 |
| `glitchcore` | `*` | 兼容建议（历史元数据保留）。 |

---

## 2. 编译期同级契约（Gradle 构建依赖）

构建 `roadweaver-next` 时，Gradle 需要读取以下同级仓的契约/开发 JAR（可通过 `-P` 属性指定路径，详见 [构建指南](../development/building.md)）：

| Gradle 属性 | 默认相对路径 | 用途 | 是否打入主包 |
| --- | --- | --- | --- |
| `worldgenApiProjectDir` | `../plaincraft-worldgen-api` | 提供 `roadweaver-api-contract-named.jar`（编译/测试）、`roadweaver-api-fabric-devmod.jar`（开发运行）及 `roadweaver-api-intermediary.jar`（API 分离验包） | ❌ 严禁打入 |
| `greatWallInteropJar` | `../plaincraft-great-wall/build/interop/plaincraft-great-wall-interop.jar` | 提供长城只读互操作接口 `WallRoadApi`（仅 `compileOnly`） | ❌ 不打入 |
| `streamsPlanApiJar` | `../streams-reflowing-src/build/contract/streams-plan-api.jar` | 提供纯 Java 河流契约 `RiverPlanApi`（`compileOnly` + `testImplementation`） | ❌ 不打入 |
| `dioramaDevJar` | `../diorama/versions/1.21.1/build/devlibs/diorama-0.11.0+1.21-1.21.1-dev.jar` | 提供 Mojang named 映射的 Diorama 开发件以供 Loom 重映射调用点（`compileOnly` + `testImplementation`） | ❌ 不打入 |

---

## 3. API 分离构建守卫（`gradle/separate-road-api.gradle`）

`fabric:check` 阶段会自动执行 `verifySeparateApi` 与 `separateApiRegression`，对 `remapJar` 产物进行严格检查：
1. `fabric.mod.json` 中必须存在 `"id": "roadweaver"` 且 `depends.roadweaver_api == ">=1.3.0"`。
2. 道路主包及嵌套 `.jar` 中不得包含任何 `net/shiroha233/roadweaver/api/*.class`。
3. 不得在 `META-INF/jars/` 中以改名嵌套 JAR 形式内嵌 `id == "roadweaver_api"`。
