# 构建指南

RoadWeaver Remastered 使用 **Architectury Loom 1.7 + Gradle 8.8 + JDK 21** 构建，并且要求外部同级契约 JAR（不内嵌第三方 API 或地图实现）。

---

## 1. 环境与前置条件

| 工具 / 组件 | 要求 |
| --- | --- |
| **JDK** | **Java 21**（`build.gradle` 设置 `options.release = 21` 与 Toolchain 21） |
| **Gradle** | **Gradle 8.8**（或使用仓库自带 `./gradlew` / `gradlew.bat`） |
| **Python** | **3.12+**（执行源码规模检查与契约脚本） |

---

## 2. 准备同级契约构建件

根据 `build.gradle`、`common/build.gradle` 与 `fabric/build.gradle`，在构建 `roadweaver-next` 前需在同级工作目录下准备好 4 份契约/开发件（或通过 `-P` 属性传入绝对/相对路径）：

| Gradle 属性 | 默认查找路径 | 前置构建方式 |
| --- | --- | --- |
| `worldgenApiProjectDir` | `../plaincraft-worldgen-api` | 在 `plaincraft-worldgen-api` 构建出 `api/build/contract/roadweaver-api-contract-named.jar`、`api-fabric/build/contract/roadweaver-api-fabric-devmod.jar` 与 `api-fabric/build/contract/roadweaver-api-intermediary.jar` |
| `greatWallInteropJar` | `../plaincraft-great-wall/build/interop/plaincraft-great-wall-interop.jar` | 在 `plaincraft-great-wall` 执行 `gradle :interopJar` |
| `streamsPlanApiJar` | `../streams-reflowing-src/build/contract/streams-plan-api.jar` | 在 `streams-reflowing-src` 执行 `gradle :planContractJar` |
| `dioramaDevJar` | `../diorama/versions/1.21.1/build/devlibs/diorama-0.11.0+1.21-1.21.1-dev.jar` | 构建 Diorama `0.11.0+1.21-1.21.1` 的 Mojang named 开发包 |

---

## 3. 执行构建与打包

### 标准构建与验包

```powershell
# 完整编译、运行 Fabric 测试、编译 GameTest 并校验 API 分离守卫
./gradlew :fabric:build

# 仅打包正式重映射 JAR
./gradlew :fabric:remapJar
```

若需要指定自定义契约路径或离线复用本地缓存：

```powershell
./gradlew :fabric:remapJar `
  -PworldgenApiProjectDir=<workspace>/plaincraft-worldgen-api `
  -PgreatWallInteropJar=<workspace>/plaincraft-great-wall/build/interop/plaincraft-great-wall-interop.jar `
  -PstreamsPlanApiJar=<workspace>/streams-reflowing-src/build/contract/streams-plan-api.jar `
  -PdioramaDevJar=<workspace>/diorama/versions/1.21.1/build/devlibs/diorama-0.11.0+1.21-1.21.1-dev.jar `
  --offline --dependency-verification=off
```

---

## 4. 构建产物说明

构建完成后，正式可分发的 Fabric 模组 JAR 位于：

- **`fabric/build/libs/roadweaver-fabric-2.3.1-1.21.1-plaincraft-direct-core.0.9.321.jar`**
  - 包含 `common` 与 `fabric` 重映射后的生产代码与资源
  - 通过 `include` 内嵌 `architectury-fabric:13.0.6` 与 `cloth-config-fabric:15.0.130`
  - 随包包含 `lwjgl:3.3.3` 与 `lwjgl-opencl:3.3.3` 跨平台原生支持（Windows / Windows ARM64 / Linux / Linux ARM64 / macOS / macOS ARM64）
  - **不包含** `net.shiroha233.roadweaver.api.*`（外置运行依赖 `roadweaver_api >= 1.3.0`）

其他辅助任务：
- `./gradlew :fabric:runClient`：启动开发测试客户端（玩家名读取 `gradle.properties` 中的 `minecraft_username`）
- `./gradlew :fabric:verifySeparateApi` / `:fabric:separateApiRegression`：验证主包未内嵌 API 契约类
