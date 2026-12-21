<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**开源、自托管的 AI 服务器运维工作台。**

> `api-03` 上的 `/var/log` 使用率为什么涨到了 92%？先查清原因，改动前问我。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![最新稳定版](https://img.shields.io/github/v/release/easyshell-ai/easyshell?label=release&color=2ea44f)](https://github.com/easyshell-ai/easyshell/releases/latest)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**语言**: [English](./README.md) | 简体中文 | [繁體中文](./README.zh-TW.md) | [한국어](./README.ko.md) | [Русский](./README.ru.md) | [日本語](./README.ja.md)

---

[快速开始](#快速开始) · [核心功能](#核心功能) · [主机列表与集群](#4-主机列表与集群) · [中文文档](https://docs.easyshell.ai/zh-cn/) · [工程博客](https://easyshell.ai/zh/blog)

## 在 AI 对话里查清原因

在对话里选中 `api-03`。这个例子中，日志卷已用 92 GiB，其中 `gateway/access.log` 就占了 60 GiB，已经六天没有轮转。再看 `logrotate -d` 的输出，`/etc/logrotate.d/gateway-old` 里有一条重复规则。

AI 建议停用重复规则，轮转日志，再压缩已关闭的日志文件。你可以对照证据逐项核实方案。**Plan 模式用于规划，不代表你已授权执行修复。**

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-chat.webp" />
    <img src="docs/images/v208/light/ai-chat.webp" alt="在 AI 对话里排查 api-03 的磁盘占用" width="100%" />
  </picture><br />
  <sub>AI 对话中的磁盘排查示例。本文截图均使用英文界面和模拟生成的英文示例数据。</sub>
</p>

## 2.0.8 的 AI 运维：下次再告警，哪些操作可以自动执行？

在对话里创建运维计划，选好主机和告警阈值。开启「AI 唤醒」后，告警可以触发 AI 调查。AI 会查看最新监控数据，查明原因后提出修复方案。你可以核对目标主机，展开脚本看它会处理哪些文件，或点击「询问方案」再决定。

- **允许一次**：只批准这次执行。脚本执行成功不等于故障恢复。EasyShell 会独立复测，重新采样并在运维记录里列出修复前后的使用率。复测通过后，方案可以留作经验，下次执行仍需授权。
- **始终允许**：仅适用于符合条件的方案，且要等复测通过后，长期授权才生效。相同故障再次出现时，只有主机身份、脚本版本和监控条件都与授权一致，才可以自动修复。你可以随时撤销授权。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-ops.webp" />
    <img src="docs/images/v208/light/ai-ops.webp" alt="api-03 等主机的 AI 运维记录" width="100%" />
  </picture><br />
  <sub>运维记录分别列出故障状态和修复结果。</sub>
</p>

## 从对话到主机，谁负责什么？

**渐进式工具发现。** 模型根据排查进展查找并加载工具。从磁盘用量追问到日志轮转时，会话会保留已选工具，按需补充新工具。找到工具并不意味着获得执行权限。

**Server 和 Agent 分工。** Server 在下发前检查执行模式、目标范围、权限和审批。主机上的 Go Agent 采集指标，执行下发的任务并回传输出。Server 保存执行记录，交班时能对照方案查清实际做了什么。

## 2.0.7 性能基准：100 个 Linux 容器

EasyShell 主控的四个服务共用 2 vCPU、2 GiB 内存。另有 100 个 Linux 容器，每个运行一个 Agent。18 次空闲采样中，100 个 Agent 均在线。主机列表请求延迟为 P50 783 毫秒、P95 1456 毫秒。一次只读查询 `df -h` 在 **100/100** 个目标上成功，整项任务耗时 **25.917 秒**。这项测试不计故障定位、修复或复测耗时。

[查看测试方法、完整报告和原始数据](https://easyshell.ai/zh/benchmarks/easyshell-2-0-7-rca-100)

## 快速开始

### 在雨云预装 EasyShell

购买雨云服务器时，可在「操作系统与预装软件」中勾选 EasyShell，最低推荐配置为 **2 核 2 GB（2C2G）**。下方按钮为推广链接。

[![在雨云部署 EasyShell](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://www.rainyun.com/MTg5Mjcw_)

### 在 Linux 上自托管

在受支持的 Linux 主机上安装：

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

在私密终端执行 `easyshell token` 读取一次性设置令牌。打开 `http://localhost:18880/setup`，按[安装指南](https://docs.easyshell.ai/zh-cn/getting-started/quick-start/)输入令牌、创建首个账号。**没有默认账号。** 接入一台测试主机、配置 AI 模型，然后在 AI 对话中选中主机，切换到 **Plan** 模式试试：

> 查看所选主机最近一次磁盘使用率，标出超过 85% 的文件系统。不做任何变更。

---

## 核心功能

### 知识库

通过输入框的 `+` 菜单给单条消息附加文件，或选用知识库、Skills 和 MCP 连接。MCP 调用限于符合条件的只读工具，遵循已配置的审批规则。对话里可以跟踪子任务，把调查结论写进项目笔记。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/knowledge.webp" />
    <img src="docs/images/v208/light/knowledge.webp" alt="EasyShell 知识库" width="92%" />
  </picture>
</p>

### 1. 主机安全、审批与审计

主机安全台账保存风险级别、观测证据、AI 评估和处置历史。脚本下发按风险分级，低风险任务可以自动执行，适用的 AI 操作可显式配置自动确认。工作流支持单独的人工审批步骤。具体执行限制见 [SECURITY.md](./SECURITY.md)。

### 2. 工作流引擎

把重复的运维步骤放到可视化画布上，组合脚本、条件分支、AI 分析、通知与人工审批。已发布的工作流有版本，每次运行都可以按步骤回看结果。详见[工作流指南](https://docs.easyshell.ai/zh-cn/guides/workflow/)。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/workflows.webp" />
    <img src="docs/images/v208/light/workflows.webp" alt="工作流编辑器中的磁盘容量检查流程" width="92%" />
  </picture>
</p>

### 3. 多主机终端与文件管理

多主机终端和文件工作台最多并排打开十台主机。Web 终端支持多标签页和缓冲区搜索，无需安装本地 SSH 客户端。每台主机有独立的文件面板，支持批量选择、上传下载和跨主机传输。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/terminal.webp" />
    <img src="docs/images/v208/light/terminal.webp" alt="浏览器中的终端工作台" width="92%" />
  </picture>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/files.webp" />
    <img src="docs/images/v208/light/files.webp" alt="主机文件管理器" width="92%" />
  </picture>
</p>

### 4. 主机列表与集群

在表格或卡片视图中查看受管主机。按主机名、IP、集群或在线状态筛选，并查看 CPU、内存、磁盘趋势和最近心跳。支持逐台添加、CSV 批量导入以及主机 Agent 的部署和升级。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/hosts.webp" />
    <img src="docs/images/v208/light/hosts.webp" alt="受管主机列表" width="92%" />
  </picture>
</p>

按环境或服务分组，在集群页查看成员数量、在线状态和资源概况。

**规则引擎。** 按操作系统、CPU、内存、磁盘容量、主机标签或 Shell 输出自动归类。条件组可嵌套，并分别选择「满足全部」或「满足任一」。发布前先预览谁会加入或移出；计划或手工刷新后，可在刷新记录里核实实际变更。[查看规则引擎用法](https://docs.easyshell.ai/zh-cn/guides/rule-engine/)。

### 5. 运维仪表板

在仪表板上看主机健康、任务执行、待处置风险和待审批事项。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/dashboard.webp" />
    <img src="docs/images/v208/light/dashboard.webp" alt="EasyShell 运维仪表板" width="92%" />
  </picture>
</p>

另可切换到 **Game View**，按集群查看哪些主机需要关注。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/game-view.webp" />
    <img src="docs/images/v208/light/game-view.webp" alt="Game View 按集群展示 10 台主机，并标出 CPU 使用率偏高的 worker-03。" width="92%" />
  </picture>
</p>

### 6. 脚本库与 AI 脚本助手

> 描述需求，让 AI 起草脚本，检查差异后再决定是否执行。

AI 脚本工作台是一个双栏编辑器，你只需用自然语言描述需求，AI 即可针对目标操作系统生成（或修改）Shell 脚本。支持实时流式输出，内置差异比对视图（Diff View）精准定位改动，并提供中文摘要解释修改内容。

也可以从官方脚本市场选择一份运维手册，另存为本地副本后修改。

**工作流程：**
1. **描述** —— 用自然语言描述需求，选择目标操作系统
2. **生成** —— AI 实时生成脚本草稿
3. **审查** —— 内置差异比对视图高亮显示所有变更；摘要标签解释修改内容
4. **应用** —— 保存至脚本库，或在通过权限检查和必要的审批后下发执行

### 7. AI 任务编排

> 检查所选主机的磁盘和内存，标记占用超过 80% 的项，并给出修复建议。

AI 可以结合主机上下文调查问题，并起草排查计划。需要运行脚本时，请按当前模式和风险策略处理。

**工作流程：**
1. **指令** —— 在 AI 对话中描述高层级运维目标（如「检查所有主机磁盘使用率」）
2. **规划** —— AI 将目标拆解为多步执行计划（探索 → 分析 → 报告）
3. **执行** —— 在授权范围内并行下发脚本，自动收集各台主机的结果
4. **报告** —— AI 生成包含风险评估和操作建议的结构化分析报告

### 8. AI 定时巡检

> **定时任务 → 脚本执行 → AI 智能分析 → 智能告警** —— AI 分析输出结果并自主决策是否告警。

通过 Cron 表达式安排巡检任务，并从内置脚本库中选择脚本。EasyShell 按计划将脚本分发至 Agent，收集输出内容（磁盘、内存、服务、日志），交由 AI 模型进行智能分析，**由 AI 判断是否需要告警** —— 只在真正需要关注时才推送通知。

**工作流程：**
1. **配置** —— Cron 表达式 + 脚本（从脚本库选择或自定义）+ AI 分析提示词 + 通知规则
2. **执行** —— EasyShell 按计划将脚本分发到目标 Agent
3. **分析** —— 输出发送到 AI 模型（OpenAI / Gemini / GitHub Copilot / 自定义）进行智能分析
4. **通知** —— AI 评估严重程度，在需要时通过机器人频道推送告警

**通知模式：** 始终推送、失败时推送、警告时推送、或 **AI 自主决策** —— AI 模型评估输出内容并自主判断是否需要告警。

**支持的机器人频道** ([配置指南](https://docs.easyshell.ai/configuration/bot-channels/)):

| 机器人 | 状态 |
|-----|--------|
| [Telegram](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |
| [Discord](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |
| [Slack](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |
| [钉钉 (DingTalk)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |
| [飞书 (Feishu)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |
| [企业微信 (WeCom)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支持 |

### 9. 任务中心、实时日志与审计

> 实时观察脚本在所有目标主机上的执行过程。

当你下发脚本时，EasyShell 会从每个 Agent 实时流式传输输出内容。彩色日志、时间戳和按主机筛选功能，让你能即时发现问题 —— 无需再等待批处理任务完成。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/tasks.webp" />
    <img src="docs/images/v208/light/tasks.webp" alt="任务中心的执行记录" width="92%" />
  </picture>
</p>

审计日志可查询任务下发、审批、风险处置等事件，查看操作人、目标和结果。

## 工作流细节

<details>
<summary>查看工作流节点、传参和运行机制</summary>

#### 一条工作流长什么样

```
开始 ──> 采集磁盘用量 ──> 整理结果 ──> 超过阈值？ ──IF──> 发送告警 ──> 结束
                                          └────────ELSE──────────────┘
```

- **开始**：声明入参（名称、类型、是否必填、默认值、说明）。触发弹窗按这些声明自动生成表单。
- **脚本执行**：在指定 agent / 集群 / 标签上运行脚本，落到真实 Task。
- **数据映射**：把上游输出整理成命名变量，避免下游到处写长路径。
- **条件分支**：一个表达式，两个真实出口 `IF` / `ELSE`；只走命中的那一条。
- **AI 分析**：把上游输出交给平台已配置的模型做结论分析（**只分析，不执行命令**）。
- **人工审批**：挂起运行，等待有效账号批准/拒绝；`script-exec` 的最终确认必须由当前执行账号完成，是高危脚本的唯一合法放行通道。
- **通知**：推送到已配置的机器人渠道；推送失败会如实记录，不会谎报已送达。
- **等待**：按秒等待，取消不会被 sleep 卡住。
- **结束**：声明本次运行的最终输出字段，运行详情直接展示这份结果。

#### 十二类节点

| 节点 | 作用 | 输出（下游可引用） |
|------|------|------------------|
| `start` | 声明运行入参，工作流唯一入口 | 每个入参：`nodes.start.output.<name>` |
| `script-exec` | 在目标主机执行脚本，落到真实 Task | 脚本 stdout（文本或 JSON），整体引用 |
| `transform` | 数据映射 / 重命名 / 拼接 | `nodes.<key>.output.<name>` |
| `condition` | 表达式求值，IF / ELSE 双分支 | `nodes.<key>.output.result`（boolean） |
| `ai-analyze` | 读上游输出做运维语义分析 | `.text` / `.json` / `.structured` / `.truncated` |
| `llm` | 通用大模型：提示词 → 文本或结构化 JSON | `.text` / `.json` / `.structured` / `.model` |
| `classifier` | 问题分类器：按模型分类结果路由 | `.class` / `.reason` / `.raw` |
| `code` | JS / Python 数据变换（隔离沙箱） | 代码返回的 JSON 值 |
| `approval` | 挂起运行等待人工审批 | `.decision` / `.comment` / `.decidedBy` |
| `notify` | 推送消息到机器人渠道 | `.delivered` / `.failed` / `.skipped` |
| `wait` | 等待指定秒数 | `.waitedMs` |
| `end` | 声明工作流最终输出 | 运行详情的 `output` |

`approval` 还有一个 `mode: "human-confirm"` 配置变体——更轻的「仅确认」闸门，复用同一张审批行、
同一套挂起/恢复状态机，而不是另造第二套机制。

#### 节点之间如何传参

编辑器里不需要背路径。所有模板、参数、映射、条件字段右侧都有**变量选择器**，按「工作流入参 /
上游节点 / 输出别名」分组，只列出当前节点真正能读到的祖先变量。选中即插入：

- **模板字段**（脚本参数、通知模板、审批详情、数据映射、AI 输入、结束输出）用 `${路径}`：
  ```text
  磁盘 ${nodes.probe.output.mount} 使用率 ${nodes.probe.output.usage}%
  ```
- **表达式字段**（条件、边条件）用裸路径：
  ```text
  nodes.metrics.output.usage > run.input.threshold
  ```
- **脚本正文**仍用脚本库约定的 `{{NAME}}` 槽位，取值来自 parameters（值本身可以是 `${路径}`）。
  例：脚本写 `systemctl restart {{SERVICE}}`，参数 `SERVICE = ${run.input.service_name}`。

路径规则：

| 来源 | 写法 |
|---|---|
| 运行入参 | `run.input.<name>` |
| 开始节点输出 | `nodes.<startKey>.output.<name>` |
| 上游节点输出 | `nodes.<key>.output` / `nodes.<key>.output.<field>` |
| 输出别名 | `<outputVar>` / `<outputVar>.<field>`（与 `nodes.<key>.output` 等价） |

值只对该节点的**拓扑后继**可见；引用非祖先节点会在发布期报
`EXPRESSION_REFERENCE_NOT_ANCESTOR`，运行期也读不到。单值上限 8192 UTF-8 字节；超出则存头尾
preview 并带 `truncated` 与 warning。没有 secret 注入通道：凭据请留在主机自己的凭据管理里。


开始节点不是一堆原始 JSON：它用字段编辑器声明 `label`（显示名）、`name`（变量 key）、
`type`（string / number / boolean / json）、是否必填、默认值、说明；string 字段还可以维护
`options`，触发弹窗会把它渲染成下拉选择，而不是让用户手输。条件节点也提供
「变量 + 运算符 + 值」的结构化构建器，复杂表达式再切到高级手写模式。

#### 条件分支：IF / ELSE 是真实的门控

条件节点只有一个表达式，节点求值得到 `true` / `false`，两个出口分别接 `IF` 和 `ELSE`。
运行时引擎按上游节点的 `result` 决定哪条边走，另一条不通行；上游输出缺失时两条都不走
（fail-closed），绝不会「条件没求出来就默认放行」。边上的 `IF` / `ELSE` 标签在浅色与深色主题下
都可读，条件原文在节点配置里编辑。

#### AI 节点：文本、结构化 JSON 与分类路由

- `ai-analyze`：读上游运维输出，产出分析结论；支持 `text` 与结构化 `json` 两种输出模式。
- `llm`：通用大模型节点，可选 provider / model、系统提示词、用户提示词、温度；支持
  `text` 与结构化 `json`，JSON Schema 作为提示约束，解析失败会自动重试一次修复。
- `classifier`：Dify 风格问题分类器，配置 1–10 个 class（名称 + 描述），模型返回
  `{"class":"...","reason":"..."}`；每个 class 在画布上有一个真实出边把手，另有 `default`
  兜底。模型返回未知 class 时节点直接失败，绝不静默路由。

三类节点都复用平台「系统设置 → AI」的模型配置，不新建 AI 通道；输入/输出都过敏感信息脱敏。
它们**只产出文本/JSON/分类结果，不具备执行能力**：即使输出里写了 `rm -rf`，也不会获得派发授权。
要让 AI 的结论变成操作，必须由人写成脚本，并经过 `approval` 节点与风险门禁；LLM/AI 输出也
禁止直接作为脚本的 `raw` 参数。

明确不做：AI Agent 自主调工具、AI 生成脚本直接执行。`CommandRiskEngine` 是模式匹配，语义
层面的提示注入不能靠它单独兜底。

#### 代码节点：数据变换沙箱，不是主机执行器

`code` 节点支持 JavaScript / Python，用来做字段提取、格式转换、拼接等数据变换：

```javascript
function main(input) {
  return { total: Number(input.a) + Number(input.b) };
}
```

```python
def main(input):
    return {"total": float(input["a"]) + float(input["b"])}
```

- 输入通过 `inputs` 映射声明，值可以是上游变量；代码在 **GraalVM Polyglot 沙箱**中执行：
  无宿主对象、无文件/网络/环境变量/进程/线程访问，超时强制关闭上下文。
- 返回值必须是 JSON 可序列化类型，写入 `nodes.<key>.output`。
- 它不操作服务器。要在主机上执行命令，仍然使用 `script-exec` + agent。

#### 失败策略

每条边（以及整个 definition）可选择上游失败时下游节点怎么办：

| 策略 | 效果 |
|------|------|
| `abort` | 本节点及全部未开始节点被取消，run 终态 `failed` |
| `skip`（默认） | 本节点标记 `skipped`，其下游再按各自策略判断 |
| `partial` | 上游失败也执行本节点，失败的上游 output 视为不存在 |

多条入边策略不一致时**取最严格**（`abort > skip > partial`）。无法识别的策略一律按 `abort`
处理 —— 失败方向是闭合的，永远不会是放开的。

#### 编辑器

- 左侧节点库按「入口 / 执行 / 流程 / 人工」分组，带一句话说明与搜索。
- 中间画布自适应高度；节点卡片直接显示类型、输入输出摘要、输出变量与运行状态。
- 右侧检查器分「配置 / 数据 / 说明」三页：配置字段、当前节点能读到的上游变量、节点用途与示例。
- 顶栏「帮助」有 4 步入门、变量语法、节点速查与完整示例；「模板」提供磁盘巡检、服务重启审批、
  批量健康检查三个可直接改的起点。
- 画布完整支持框选、对齐吸附、撤销/重做、小地图、自动布局、复制/粘贴、快捷键；连线在客户端
  先校验（不自连、不重复、不成环、开始不能有入边、结束不能有出边），服务端仍是权威。

#### 运行监控与审计

运行详情页是一张按实际发生情况着色的只读画布，旁边是节点表格。点节点可查看输入、输出、错误、
attempt、关联 Task，并对该节点做一次**试运行**（不重跑整条工作流）。结束节点声明的输出直接
显示在「运行输出」里。

每次运行都记录到足以还原「发生了什么、为什么」：不可变的定义版本及其 SHA-256、完整入参快照、
每节点的输入与输出及指纹、attempt 序号、Task id、派发时的 agent 版本、以及 run 启动时生效的
风险规则快照。五类高危事件（发布、批准、拒绝、触发、取消）同步写审计，审计写失败即使业务失败。

#### 当前边界

以下仍**未实现**，规划前请先看：cron / webhook 触发器、HTTP 请求节点、并行 fan-out/fan-in、
子工作流、循环、artifact 存储、secret 注入、dry-run / replay、跨实例调度。单节点试运行已在运行
详情页接入，但它只适用于已经存在的 run。

完整上手流程见[《Workflow 从 0 到 1》](https://docs.easyshell.ai/guides/workflow/)，缺失的功能
欢迎提交建议。

---

</details>

## 部署与更新

安装器会自动准备 Docker、下载并校验 2.0 发布包、创建私有密钥卷并启动服务：
**不需要 `.env`、不需要生成密钥、不需要手动配置**。首次启动时会生成数据库密码、JWT 密钥、
加密密钥和 agent 注册密钥，存入 `easyshell_secrets` 数据卷，之后每次启动复用同一份。

安装目录为 `~/easyshell`，常用命令：

```bash
cd ~/easyshell
./install.sh status     # 查看容器与健康状态
./install.sh update --maintenance-confirmed  # 备份后更新
./install.sh uninstall  # 完整卸载：容器、数据卷、镜像、安装目录和 easyshell 命令
./install.sh uninstall --keep-data  # 只删除容器，保留数据卷、镜像和安装目录
./install.sh --build    # 用当前源码构建镜像后启动
```

默认路径无需本地构建 —— 预构建镜像将自动从 [Docker Hub](https://hub.docker.com/u/laolupaojiao) 拉取；
如需运行当前源码（包含尚未发布的安全修复），请使用 `--build`。

首次设置、远程访问和升级细节见[安装指南](https://docs.easyshell.ai/zh-cn/getting-started/quick-start/)。升级保留数据库和私有密钥卷，不会重新开启初始化。

部署到其他机器上的 agent 需要一个可达的 Web 地址（Nginx 端口，默认 18880）：在 `.env` 中设置
`PROVISION_SERVER_URL`，或在 UI 的「系统管理 → 系统配置」中设置 `server.external-url`。
后端 18080 默认只绑定回环地址，Agent 不应直连。

> **想使用 GHCR？** 在 `.env` 中设置：
> ```
> EASYSHELL_SERVER_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-server:latest
> EASYSHELL_WEB_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-web:latest
> ```

> **开发者？从源码构建：**
> ```bash
> docker compose -f docker-compose.build.yml up -d
> ```

---

## 完整功能集

| 类别 | 功能特性 |
|----------|----------|
| **AI 智能** | AI 脚本助手（生成 / 修改 / 差异比对 / 摘要）、AI 任务编排（多步计划、并行执行、深度分析）、AI 定时巡检（Cron 定时、AI 输出分析、智能告警决策、多频道机器人推送）、AI 对话、巡检报告、操作审批 |
| **运维操作** | 脚本库、批量执行、实时流式日志、集成文件管理器的 Web SSH 终端、**工作流引擎**（可视化 DAG 画布、节点传参、失败策略、人工审批、运行监控） |
| **基础设施** | 主机管理、实时监控、集群分组、Agent 自动部署 |
| **系统管理** | 用户管理、系统配置、AI 模型设置（OpenAI / Gemini / Copilot / 自定义）、风险控制 |
| **平台特性** | 多语言界面、深色/浅色主题、响应式设计、审计日志 |

---

## 架构

```
┌──────────────┐       HTTP/WS        ┌──────────────────┐
│  EasyShell   │◄─────────────────────►│   EasyShell      │
│    Agent     │  register / heartbeat │     Server       │
│  (Go 1.26)   │  script exec / logs   │ (Spring Boot 4.2)│
└──────────────┘                       └────────┬─────────┘
                                                │
                                       ┌────────┴─────────┐
                                       │   EasyShell Web   │
                                       │ (React + Ant Design)│
                                       └──────────────────┘
```

## 技术栈

| 组件 | 技术 |
|-----------|-----------|
| Server | Java 17, Spring Boot 4.2, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| Agent | Go 1.26, 单一二进制文件, 零运行时依赖 |
| Web | React 19, TypeScript, Vite 8, Ant Design 6 |
| Database | MySQL 8.4 |
| Cache | Redis 7 |

## 项目结构

```
easyshell/
├── easyshell-server/           # 中央管理服务器 (Java / Spring Boot)
├── easyshell-agent/            # Agent 客户端 (Go, 单一二进制文件)
├── easyshell-web/              # Web 前端 (React + Ant Design)
├── docker-compose.yml          # 生产环境部署 (拉取预构建镜像)
├── docker-compose.build.yml    # 开发环境部署 (从源码本地构建)
├── Dockerfile.server           # Server + Agent 多阶段构建
├── Dockerfile.web              # Web 前端多阶段构建
├── .github/workflows/          # CI/CD: 构建与发布 Docker 镜像
└── .env.example                # 环境变量配置模板
```

## 文档

访问 **[docs.easyshell.ai](https://docs.easyshell.ai)** 获取：

- 安装与部署指南
- 快速入门指引
- 配置参考
- 开发指南

## 社区

[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

加入我们的 Discord 社区获取支持、参与讨论并获取更新动态：
**[https://discord.gg/akQqRgNB6t](https://discord.gg/akQqRgNB6t)**

## Star 趋势

<a href="https://www.star-history.com/?type=date&amp;repos=easyshell-ai%2Feasyshell">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date&amp;theme=dark" />
    <img src="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date" alt="EasyShell GitHub Star 趋势图" />
  </picture>
</a>

## 许可证

本项目采用 [MIT 许可证](./LICENSE) 开源。
