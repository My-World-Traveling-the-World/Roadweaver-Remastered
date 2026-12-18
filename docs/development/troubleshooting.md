# 开发与构建排错

---

## 1. Gradle 报错缺少同级契约 JAR

### 现象
执行构建时提示：
- `缺云游四海世界生成 API 开发件：...`
- `缺长城 interop jar：...`
- `缺河流计划契约，请先在 streams-reflowing-src 执行 planContractJar`
- `缺少 Diorama 0.11.0 Mojang named 开发包：...`

### 解决方法
确认同级仓库已按顺序先生成契约包（见 [构建指南](building.md#2-准备同级契约构建件)），或使用 `-PworldgenApiProjectDir`、`-PgreatWallInteropJar`、`-PstreamsPlanApiJar`、`-PdioramaDevJar` 指定实际路径。

---

## 2. `separateApiRegression` / `verifySeparateApi` 失败

### 现象
`roadweaver-fabric-*.jar` 验包报错 `道路主包含有外置契约类` 或 `道路主包嵌入了独立前置`。

### 排查
检查是否错误地将 `roadweaver-api` 设为 `include(...)` / `shadowCommon(...)`，或在 `common/src/main/java` 中误建了 `net.shiroha233.roadweaver.api.*` 包下的类。公共契约类只能放在 `PlainCraft-Worldgen-API`。

---

## 3. `check_source_sizes.py` 报错超过千行

### 现象
`AssertionError: 有效代码超过千行，需按职责拆分`

### 排查
`scripts/audit/check_source_sizes.py` 使用 JDK 词法器统计生产、测试、GameTest 与维护脚本的有效非注释代码行数。请将超限文件按单一职责拆分至合理边界。

---

## 4. `ConfigKeyTableConsistencyTest` 或中文规范守卫失败

### 现象
- `ConfigKeyTableConsistencyTest` 失败：在 `*Config.java` 新增/删除/改名了字段，但未同步修改对应的 `*Keys.java` 或默认值/顺序不一致。
- `ChineseCommentGuardTest` / `ChineseLogGuardTest` 失败：生产类缺少文件头中文职责注释（`/* 文件职责：... */`）或日志文本缺少中文说明。

---

## 5. `compileTestJava` 报 `com.sun.tools.javac` 访问受限

`common/build.gradle` 为 `compileTestJava` 与 `JavaExec` 配置了 JDK 21 模块导出参数（`--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED` 等）。若通过 IDE 直接运行单测失败，请改为使用 Gradle 运行器执行 `:common:roadJUnitRegressionSuite` 或在 IDE Run Configuration 中补齐相同的 `--add-exports` JVM 参数。

---

## 6. Windows `verify.ps1` 报 Gradle Daemon 不可达

`verify.ps1` 内置了针对 `Could not connect to the Gradle daemon` 的 4 次有限重试，且严禁按 `java` 进程名强杀无关游戏或兄弟模组工作进程。若连续 4 次不可达，请检查本地回环端口（Loopback）或防火墙设置，或手动执行 `./gradlew --stop` 后重跑。
