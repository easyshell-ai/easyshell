# Web 精简版交付记录

范围仅 easyshell-web；未运行 Gradle、提交、部署或修改其他 agent 的文件。

## 已实施

- 有效账号全局能力：移除主机 ACL 设置页/路由/API、账号角色列和选择、任务主机批量授权查询及工作流目标授权分页查询。
- 主机管理动作全局可用，终端仍要求实际在线主机；读取主机时保留过时响应保护。
- 脚本和工作流不再表达公开/私有使用权限；创建者仍可展示。
- 工作流不再设置 approverRole，保存旧节点时清除该键；明确业务确认与危险执行风险确认的区别。
- 首次初始化路由门控：仅服务端明确未初始化进入 setup；请求失败保留错误并重试；初始化成功进入登录；已初始化不能进入 setup。普通业务路由切换不卸载门控内页面。
- setup 表单长度对齐后端 DTO：token ≤4096，username 3–64，password 6–128，email ≤128。setup token 不写 storage 或日志。
- setup 结构化 503 部署提示经过现有脱敏后保留；其他业务 503 处理不变。
- 任务确认摘要展示状态/有效期/实际派发任务入口；AI列表及聊天确认卡根据服务端 confirmable 控制动作。BANNED 不创建前端继续确认入口。
- 确认页展示后端冻结 targets[{agentId,generation}]、scriptPreview、timeoutSeconds、expiresAt 和 submittedBy；所有账号可读，仅提交账号可确认/拒绝。前端不重新解析动态目标。A/B 交叉 UI 测试验证冻结预览与本人操作限制。
- 系统配置秘密掩码编辑时清空输入，留空不保存该项，必须输入新值更新；不会把 *** 写回。
- 定时任务展示 executionUserId 并支持重绑有效账号；新建默认当前账号；待确认报表使用 pending_confirmation 状态及本人确认入口。
- 工作流读取 output._outputState 的 preview/damaged 标记，分别显示预览/损坏提示；单节点预演明确不等同真实派发。
- 新字符串均有中英文，保留既有流会话、会话 epoch、过时请求及 ReactFlow 选择态边界。

## 后端契约依赖

- GET `/api/v1/setup/status` → `R<{initialized:boolean}>`。
- POST `/api/v1/setup/complete` `{setupToken,username,password,email?}` → `R<void>`；仅 code=200 视为完成。
- 任务详情 `confirmation?: {id,status,dispatchedTaskId,expiresAt,confirmable}`。已消费 status 为 confirmed，dispatchedTaskId 指向实际任务。
- 普通 `/submit-approval`、AI approve/reject 保持原路径，由后端精确证据和单次消费决定执行资格。
- 定时任务 executionUserId；报表 pendingTaskId/executionTaskId（待确认时优先链接具体请求任务）；节点 output._outputState 使用 preview/damaged/complete。
- 执行账号变更使用 PUT `/api/v1/ai/scheduled-tasks/{id}/execution-account` `{executionUserId}`。报表执行状态与 postprocessState 分开展示，success 不代表通知送达，未知状态不提供自动重发。
- 后处理最终状态 completed_delivered / completed_notification_failed / completed_skipped / failed_unknown / processing_unknown / pending 均有双语说明；通知失败与执行成功可同时显示，冻结受众由后端维护。
- 系统配置 secret 返回 `***`；留空不更新语义由前端不调用单项保存实现。

## 验证证据

最新审查串行日志位于 `/tmp/opencode/lite-web-final-review-{unit,lint,typecheck,build,visual}.log`。冻结预览/本人按钮最后定向 `/tmp/opencode/lite-web-frozen-final.log`；最新浏览器产物 `dist` 已由 `/tmp/opencode/lite-web-browser-build.log` 成功构建。上一轮 `/tmp/opencode/lite-web-delivery-visual.log` 34 passed/22 skipped/1 failed（light-1440 P95=50ms >40ms）。早期共享日志曾被重叠旧进程覆盖。

最终全量单元检查 57 文件/503 用例通过，lint 0 errors/85 warnings，typecheck/build 通过。最后冻结预览补充定向六条通过，postreview lint/typecheck 与 browser-build 再次通过。

视觉主机和工作流确认说明截图已人工检查并定向更新基线。早期两次单 worker 全量均 34 passed/22 skipped/1 failed，dark-1440 workflow-perf P95 约 50ms，大于 max(40,idleP95*2)=40ms；后续一轮该性能用例通过，仅剩预期确认说明截图变化，现已更新。未放宽阈值，也未更改画布状态管理；仍需关注性能波动。最终结果以 delivery-visual 日志为准。

最终 review 视觉：34 passed / 22 skipped / 1 failed，画布性能全部通过，唯一 AI 聊天路由 5 秒内找不到 textarea。保持原断言重跑该路由成功（`lite-web-ai-chat-visual-retry.log`）。因此有完整运行未全绿的波动记录，不宣称无条件全绿。

最终 completed 串行检查已全部通过：57 文件/503 用例；lint 0 errors/85 warnings；typecheck/build 成功；visual 35 passed/22 skipped，0 failed。日志 `/tmp/opencode/lite-web-completed-{unit,lint,typecheck,build,visual}.log`。早期异常保留，不删除证据；config 测试静态消息清理后没有未处理 React 调度异常。

真实隔离 runtime 的双账号/setup/跨账号脚本/审计、专用 Agent echo、本人 MEDIUM 私有目录确认、终端 pwd/echo、文件 UI 上传下载及最小纯数据/Agent 工作流闭环均已验证。详细记录 `/tmp/opencode/easyshell-lite-proof/UI-ACCEPTANCE-SUMMARY.md`。该 runtime 为旧中间 schema 功能证据，不代表正式 1.1.2→最终 lite 迁移通过；未 repair 或升级现库。

## 冻结与最终迁移验收边界

- 本轮 UI 已充分验收，前端暂冻结，仅修复后续发现的实际缺陷，不继续扩大功能或重构。
- 正式 **1.1.2→最终 lite** 迁移后的新 runtime 尚未完成前端真实验收；需主 agent 在新 runtime 就绪后重新验收初始化/升级状态、双账号全局能力、风险确认、Agent 执行与工作流关键路径，不能沿用旧中间 schema 的通过记录替代。
- 新 runtime 凭据由主 agent 管理，本次文档更新未读取或修改该凭据。
- `vite.lite-proof.config.ts` 是主 agent 维护的临时验收配置，不属于产品变更，不纳入本轮提交；由主 agent 在最终迁移新 runtime 验收后删除。本轮全量 web 检查不构成对该临时配置的产品交付承诺。

浏览器视觉使用 API fixture，不能证明真实后端/MySQL/Agent、并发初始化和实际派发完整链路。
