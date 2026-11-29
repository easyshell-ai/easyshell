# Resource conversation picker integration

Import `ResourceConversationPicker` from `./ResourceConversationPicker`.
Props: `open`, `onClose`, `locator: { type: 'HOST' | 'CLUSTER', id: string }`,
`onSelect(sessionId, resourceAgent)`. The same callback handles creation and history selection.
Optional `onAfterClose` runs after the modal closes. Keep the picker mounted with
`open={false}` until this callback when clearing its locator. Office integration then
restores focus to the original host/supervisor button because its Drawer chat button
has already been removed. Titles are limited to 128 characters in the input and hook;
oversized programmatic submissions show an editable validation error without a POST.
The caller owns closing and navigation. Navigate using opaque session/identity IDs only;
never include resource names, titles, credentials, or execution scope in URLs.

Set `open` only after an explicit user click: opening POSTs resolve and may persist a
resource identity. It then GETs history when readable. It never automatically creates
a conversation, fetches models, sends messages, or starts execution. Refresh uses GET
identity and GET history. New conversation requires a nonblank title and explicit submit.
Closing/reopening creates a new lifetime. Account epoch changes invalidate the lifetime
and require closing/reopening. API wrappers do not accept AbortSignal: local aborts
discard stale results but do not cancel server-side work already accepted.

Availability comes exclusively from server qualification. Missing controllers produce
an error; the component does not invent a usable identity. Archived/closed conversation
qualification does not hide history when `historyReadable` is true.

The single Ant Design modal uses theme tokens, responsive width, focus trapping,
Escape dismissal and trigger focus restoration. Title rendering reuses `maskChatSecrets`.
No route changes or shared hooks are required by this component.

## Translation handoff

Add the following nested `resourceChat` objects to both locale files in the integration
change. Every component call already has an English `defaultValue`.

English:

```json
{
  "resourceChat": {
    "title": "Resource conversations",
    "expired": "Your account changed. Close and reopen to continue.",
    "error": "Could not complete the request. Close and reopen, or refresh available history.",
    "history": "History",
    "conversation": "Conversation",
    "execution": "Execution",
    "available": "Available",
    "unavailable": "Unavailable",
    "qualificationNotice": "Availability is checked by the server. Archived resources can retain readable history.",
    "newTitle": "New conversation title",
    "titleTooLong": "Use a conversation title of 128 characters or fewer.",
    "create": "Create new conversation",
    "refresh": "Refresh history and availability",
    "untitled": "Untitled conversation",
    "archived": "Archived",
    "empty": "No conversations yet. Create one when you are ready.",
    "historyUnavailable": "History is unavailable.",
    "loading": "Loading resource conversations"
  }
}
```

简体中文：

```json
{
  "resourceChat": {
    "title": "资源会话",
    "expired": "当前账号已变更，请关闭后重新打开。",
    "error": "请求未完成，请关闭后重新打开，或刷新可用历史。",
    "history": "历史读取",
    "conversation": "对话",
    "execution": "执行",
    "available": "可用",
    "unavailable": "不可用",
    "qualificationNotice": "可用状态由服务端核定。已归档资源仍可保留可读历史。",
    "newTitle": "新会话标题",
    "titleTooLong": "会话标题不能超过 128 个字符，请缩短后重试。",
    "create": "创建新会话",
    "refresh": "刷新历史与可用状态",
    "untitled": "未命名会话",
    "archived": "已归档",
    "empty": "暂无会话，可在准备好后创建。",
    "historyUnavailable": "历史暂不可读取。",
    "loading": "正在加载资源会话"
  }
}
```
