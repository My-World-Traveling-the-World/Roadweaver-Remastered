# 参与贡献 · RoadWeaver Remastered

感谢你对 **云游四海 · 道路重制版（RoadWeaver Remastered）** 的关注！为确保代码质量、跨模组契约稳定以及架构守卫通过，请在提交 Issue 或 Pull Request 前阅读本指南。

---

## 快速导航

- [环境与构建要求](#环境与构建要求)
- [代码规范与架构守卫](#代码规范与架构守卫)
- [提交前必检清单](#提交前必检清单)
- [分支与提交流程](#分支与提交流程)

---

## 环境与构建要求

- **JDK 21**（编译目标与运行工具链均为 Java 21）
- **Gradle 8.8**
- **Python 3.12+**（用于源码规模守卫、旧契约验证与性能/路线证据脚本）
- **同级契约构建件**：构建 `roadweaver-next` 需配套 `PlainCraft-Worldgen-API`（`roadweaver_api`）、`PlainCraft Great Wall` interop jar、`Streams Reflowing` plan contract jar 及 Diorama dev jar。详细步骤请见 [构建指南](docs/development/building.md)。

---

## 代码规范与架构守卫

本仓库在 `:common:roadJUnitRegressionSuite` 中内置了多项静态与行为守卫，提交代码前必须全部保持通过：

1. **包依赖单向守卫（`ArchitectureGuardTest` / `JavaDependencyScanTest`）**
   - 严格保持现有的包分层依赖边界，不要在模型/核心层反向引用平台、渲染或规划层；若确需新增跨包引用，须说明理由并核对基线。
2. **文件规模守卫（`scripts/audit/check_source_sizes.py`）**
   - 所有受维护代码文件（`.java`、`.cl`、`.gradle`、`.py`、`.ps1`、`.bat`、`.cmd`）有效代码行数不得超过 **1000 行**，请按单一职责自然拆分。
3. **公共 API 分离守卫（`gradle/separate-road-api.gradle`）**
   - 禁止把 `net.shiroha233.roadweaver.api.*` 类或 `roadweaver_api` 嵌套 JAR 打入道路主包；公共契约类必须留在 `PlainCraft-Worldgen-API` 仓库。
4. **文档与日志语言规范（`ChineseCommentGuardTest` / `ChineseLogGuardTest`）**
   - 生产 Java 源码的文件头职责注释、新增类/关键逻辑注释与运行时日志应使用简体中文，保持与代码实际职责、输入输出、线程及副作用一致。
5. **配置元数据双向一致性（`ConfigKeyTableConsistencyTest`）**
   - 修改 `ModConfig` 下任意子配置字段时，必须同步更新对应的 `*Keys.java` 元数据与 `assets/roadweaver/lang/{zh_cn,en_us}.json`，禁止留下未接线控件或错误默认值说明。
6. **旧版契约与兼容包名守卫（`scripts/parity/verify_legacy_contract.py`）**
   - 禁止随意更改冻结资源、网络包注册、键位绑定或 `dev.streamsreflowing.compat.roadweaver.RoadWeaverPathFeature` 等兼容包名。

---

## 提交前必检清单

在提交 PR 前，请至少完成以下本地验证（Linux/macOS 可对应使用 `./gradlew`）：

```powershell
# 1. 全语言源码规模守卫
python scripts/audit/check_source_sizes.py

# 2. Fabric 平台测试、GameTest 编译与产物打包校验
./gradlew :fabric:test :fabric:compileGametestJava :fabric:remapJar :fabric:check

# 3. Common 核心 JUnit 回归套件
./gradlew :common:roadJUnitRegressionSuite

# 4. 契约与证据工具 Python 测试
python scripts/parity/verify_legacy_contract.py --api-root ../plaincraft-worldgen-api
python -m unittest discover -s scripts/parity -v
python -m unittest discover -s scripts/evidence -v
```

> 更多测试细节（含 GameTest 实机服务端测试与离线回放工具）请查看 [测试指南](docs/development/testing.md)。

---

## 分支与提交流程

1. Fork 本仓库并从目标分支创建特性/修复分支（如 `fix/a109-tunnel-envelope` 或 `docs/update-config-guide`）。
2. 确保提交内容**不包含**个人本机路径、临时日志、测试存档副本或未经授权的外部资源。
3. 编写清晰的 PR 描述，使用 [PR 模板](.github/PULL_REQUEST_TEMPLATE.md) 如实报告运行过的命令、通过范围与未覆盖的测试边界。
4. 等待 CI（`.github/workflows/contract-check.yml`）与维护者审查反馈。
