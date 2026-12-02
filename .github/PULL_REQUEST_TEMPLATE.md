## 检查单

- [ ] 表结构改动同时进入 `db/migration` 与 `db/finalmigration`，并更新 `db/final-schema/*.sql`
- [ ] 已发布迁移未修改（只新增版本）
- [ ] 后端全量测试通过（`./gradlew clean compileJava compileTestJava test`）
- [ ] 需要真实 schema 的服务端测试使用 `TemplateH2Database`；迁移测试仍从空库跑完整 Flyway 链（见 `easyshell-server/TESTING.md`）
- [ ] 前端 `npm run lint && npx tsc -b && npm test && npm run build` 通过
- [ ] 新字符串同时进入 `zh-CN.json` 与 `en-US.json`
- [ ] 改样式时同一提交更新视觉基线
