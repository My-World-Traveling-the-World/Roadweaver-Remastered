## 变更摘要
请简要说明本 PR 的目标、修改范围及解决的问题（如有对应任务编号如 `A104` / `L02` 或 Issue 编号请一并注明）。

- 关联 Issue / 任务：

---

## 变更类型
- [ ] 缺陷修复（Bug Fix）
- [ ] 新特性 / 算法改进（Feature）
- [ ] 性能优化（Performance）
- [ ] 跨模组联动（Integration）
- [ ] 文档 / 配置说明更新（Documentation）
- [ ] 测试与守卫补充（Tests / Guards）

---

## 验证范围与命令记录
> ⚠️ 请只勾选**实际运行并通过**的项目，并如实注明未覆盖范围（如未跑 GameTest 或未上真机测试）。

- [ ] `python scripts/audit/check_source_sizes.py`（源码行数守卫）
- [ ] `./gradlew :fabric:test :fabric:compileGametestJava :fabric:remapJar`
- [ ] `./gradlew :common:roadJUnitRegressionSuite`
- [ ] `python scripts/parity/verify_legacy_contract.py --api-root <path>` 与 Python 单元测试
- [ ] `./gradlew :fabric:runGametest`（如有）
- [ ] 真实世界 / 隔离服实机验证（请注明场景与版本）

**未验证 / 已知限制说明：**
- （如无则填“无”）

---

## 检查清单
- [ ] 未在变更中引入个人本机绝对路径、临时调试文件或测试存档
- [ ] 未将 `net.shiroha233.roadweaver.api.*` 类打入道路主包
- [ ] 新增/修改的注释与日志符合中文规范且与实现一致
- [ ] 若修改了配置字段，已同步更新 `*Keys.java` 与中英文语言文件
