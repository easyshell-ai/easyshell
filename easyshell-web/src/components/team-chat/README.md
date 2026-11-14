# Team chat presentation components

P5 standalone presentation only. `TeamConversationView` composes the header,
message timeline, work status and participant panel. Data comes entirely from
the parent as `TeamSession`, `TeamMessage[]`, `TeamParticipant[]`, `TeamWork[]`.
Import components and prop types from `./index`. There is no transport, polling,
draft composer, execution start, migration, optimistic reply or fake activity.

- `onReply({ replyToMessageId, topicId })` selects a typed reply reference.
- `onAddress({ participantId, purpose: 'ADDRESS' })` selects an active recipient.
- `onInspectWork(workItemId)` asks the parent to query authoritative work state.
- `onRequestCancel(workItemId)` asks the parent to request cancellation. It does
  not change local state or claim remote termination.
- Omit callbacks to omit their buttons. The composed view also omits draft
  actions if message storage is unavailable or the session archived,
  and cancellation unless `cancellationAvailable` is explicitly `true`. No disabled
  feature inventory.
- `TeamConversationViewProps.cancellationAvailable?: boolean` defaults to `false`.
  Pass `cancellationAvailable={true}` together with
  `onRequestCancel: (workItemId: string) => void` when the parent can offer a
  cancellation request. This is independent of `executionAvailable` (host
  execution capability) and `archivedAt`: existing model work can still converge
  through cancellation in an archived session. The work panel omits cancellation
  for FINISHED, CANCELLING and UNKNOWN work. This prop only controls presentation;
  it grants no authority and the backend must authorize every cancellation.
- Draft references require only `messageStoreAvailable && !archivedAt`, not
  model conversation qualification. MESSAGE_STORE_ONLY sessions can select reply
  and ADDRESS references without implying model execution or an agent reply.
- `TeamMessageListProps.participants?: readonly TeamParticipant[]` resolves
  structured `message.mentions` into read-only recipient chips. The composed
  `TeamConversationView` forwards its existing required `participants` prop.
  IDs are always shown; LEFT/UNAVAILABLE members are labeled, absent or
  cross-session members show “未知参与者”. Body `@` text never creates recipients.
  Chips have no action and grant no execution authority.
- Parent owns identity, freshness, authorization, topic qualification, pending
  requests and API errors. Pass only currently actionable callbacks. Standalone
  components intentionally do not infer qualifications from message content.
- `historyReadable` alone gates history. Execution loss does not hide history.
  PROGRESS is a historical entry, RESULT is a result entry, neither drives busy
  state. UNKNOWN is unresolved and offers inspection, never automatic retry.
- `currentUserId` is compared only to a non-legacy USER sender's actual userId.
  Legacy provenance overrides even an apparent sender and remains unknown.
- Markdown uses the existing `MarkdownContent` and `maskChatSecrets` helpers;
  source HTML is never turned into buttons. Display masking does not modify data.
- Mobile uses the same semantic DOM in a single column at 767px; tests check
  structure and CSS rules, not actual browser geometry or visual baselines.

## Translation integration inventory

Locale files are intentionally untouched in this lane. Every key below is
prefixed `teamChat.` and has the listed Chinese `defaultValue`. The integrating
parent lane must add both zh-CN and en-US resources before release.

```text
untitled = 团队会话
archived = 已归档
history = 历史读取
messageStore = 消息存储
conversation = 对话能力
execution = 执行能力
available = 可用
unavailable = 不可用
participants = 参与者
recipients = 结构化收件人
unknownParticipant = 未知参与者
role.user = 用户
role.coordinator = 协调者
role.expert = 专家
role.resource = 资源代表
participant.active = 已加入
participant.left = 已离开
participant.unavailable = 不可用
address = 指定接收人
message.text = 消息
message.progress = 进展记录
message.result = 结果
message.plan = 计划提议
message.decision = 决策引用
empty = 暂无消息
timeline = 团队时间线
unknownSource = 来源未知
system = 系统
you = 你
agent = Agent
replyReference = 回复消息
reply = 回复
work.title = 工作状态
work.queued = 排队中
work.running = 运行中
work.waiting = 等待用户
work.paused = 已暂停
work.cancelling = 已请求取消，等待确认
work.finished = 已结束
work.unknownHint = 请查证实际执行结果；不会自动重试。
work.cancelHint = 取消请求不代表远端执行已经停止。
work.inspect = 查证状态
work.cancel = 请求取消
outcome.completed = 已完成
outcome.partial = 部分完成
outcome.failed = 失败
outcome.cancelled = 已取消
outcome.unknown = 结果未知，需查证
historyUnavailable = 历史暂不可读取
```

Focused verification: `npx vitest run src/components/team-chat/team-chat.test.tsx`
and `npx eslint src/components/team-chat`.
