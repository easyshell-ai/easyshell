# EasyShell 雨云云应用（RCA）模板

首个候选版本是 **2.0.5**，使用现有私有模板 **`8220`**（`easyshell`）。模板复用正式发布的 EasyShell Web、Server 以及对应的 MySQL、Redis 镜像。发布来源是 [构建 #47549922577](https://github.com/easyshell-ai/easyshell/actions/runs/47549922577)；镜像以 [Release](https://github.com/easyshell-ai/easyshell/releases/tag/v2.0.5) 部署包中的 `verified-release-set.json` 为准。

## 给雨云的交付配置

在仓库根目录生成 RCA 控制台导入文件和版本 JSON：

```bash
python3 deploy/rainyun/render.py deploy/rainyun/releases/2.0.5.json --format rca-import > easyshell-2.0.5.rca-import.yml
python3 deploy/rainyun/render.py deploy/rainyun/releases/2.0.5.json --format rca > easyshell-rca-2.0.5.json
```

生成文件对应[雨云 API 文档](https://api.rainyun.com/)的 `controllers.rcaReleaseInput`。在[雨云控制台](https://app.rainyun.com/)打开现有模板 `8220`，按 [RCA 版本制作教程](https://forum.rainyun.com/t/topic/11296)对照创建版本。每个容器的 `command` 是 `/bin/sh`、`-c` 两个元素，`args` 是完整的单个脚本参数；导入后核对 `$` 符号及换行与 JSON 一致。公开文档将版本创建接口标为 `x-api-key-enabled: false`，因此需通过控制台创建版本。

| 应用模板字段 | 首版填写内容 |
| --- | --- |
| 应用标识 | `easyshell` |
| 应用标题 | `EasyShell` |
| 简介 | 开源、自托管的 AI 服务器运维工作台 |
| 项目链接 | `https://github.com/easyshell-ai/easyshell` |
| 官网 | `https://easyshell.ai` |
| 商店介绍 | 见下方「商店文案」 |
| 跨版本更新 | 首版先在测试项目验证再启用；验证前保持关闭 |

## 安装与首次设置

首轮安装上限合计为 **2 vCPU / 2 GiB**。雨云模板编辑器实际要求每容器的最低请求不少于 500m CPU 和 256 MiB。1C2G 已通过本地 Docker 验证，但四容器在当前 RCA 编辑器中无法按 1C2G 保存。Java 堆上限为 512 MiB。

| 容器 | 模板最低 CPU / 内存 | 安装 CPU / 内存上限 |
| --- | --- | --- |
| `web` | 500m / 256 MiB | 500m / 256 MiB |
| `server` | 500m / 512 MiB | 500m / 768 MiB |
| `mysql` | 500m / 512 MiB | 500m / 768 MiB |
| `redis` | 500m / 256 MiB | 500m / 256 MiB |

首次启动包含 MySQL 初始化和数据库迁移。Compose 为 Server 设置 5 分钟健康检查宽限；在 RCA 上以 `/api/v1/setup/status` 正常返回作为应用就绪标志。

东京测试项目中的首次实装确认各容器位于不同 Pod，共享凭据卷可用，但不能跨容器使用 `127.0.0.1`。此版改用 RCA 项目内服务连接。本地 Docker Compose 使用独立容器和服务名完成了 2C2G 复测：冷启动约 97 秒，保留卷重建约 73 秒，账号、Redis 数据和上传的附件均保留。

东京 RCA 2C2G 实例实际生效的容器限额与上表一致。首次部署约 8 分钟后完成 HTTPS 首次设置、登录、附件上传和下载，以及认证 Agent 的 WSS 握手。云端首次启动会比本地测试慢。

东京实例重启后，四个 Pod 均已换新，约 6 分钟后 HTTPS 初始化状态接口恢复。原账号仍可登录，附件与 Redis 数据仍可读取，认证 Agent 可重新完成 WSS 握手。重启期间前端页面可能已可打开，而 Server 尚未就绪，初始化状态接口会暂时返回 `502`。

1. 在应用模板页使用 **从 Docker Compose 一键导入**，导入 `easyshell-2.0.5.rca-import.yml`。雨云导入器会原样保存命令中的 `$`，所以导入文件使用单个 `$`，且首次安装令牌环境变量填空。本地启动使用独立的 `deploy/rainyun/easyshell-2.0.5.compose.yml`，由 Docker Compose 处理 `$$` 和令牌变量。
2. 按生成的 JSON 核对四容器的镜像、命令、环境变量、持久卷和最低资源。导入文件的内存字段全部使用模板档位（`256 / 512 / 512 / 256 MiB`）；Server、MySQL 的 `768 MiB` 只在安装时填写，因为模板滑块没有这个档位。若草稿已用雨云专用文件导入但内存显示 0，可直接把 Server 和 MySQL 的最小内存滑块设为 `512M`。Server 的附件、报告和运行数据分别挂载到 `/es/attachments`、`/es/reports` 和 `/es/runtime`，连同 Compose 的卷名和分隔符均不超过 32 个字符。数据目录以 `sub_path` 为准；同名凭据卷在不同容器里必须使用同一个 `sub_path`。
3. 按下表核对服务。若导入器未转换 `expose`，在对应容器的「服务」里补齐；Server、MySQL、Redis 均选择 **内部访问**，只有 Web 选择 **HTTPS 网站**。同一服务的内外端口填相同数字，协议均为 TCP。`server` 必须定义空值的 `EASYSHELL_SETUP_TOKEN` 环境变量，并绑定同名必填密码选项。保存版本，先不公开上架。
4. 在 RCA 测试项目安装实例。按上表填写安装上限；确认数据库、上传附件、报告和 Redis 均挂到持久卷。
5. 安装时为每个实例独立生成 `EASYSHELL_SETUP_TOKEN`，长度 32–96，只允许 ASCII 字母、数字、`_` 和 `-`。可通过 `openssl rand -hex 24` 生成。保存至密码管理器；启动脚本会把它保存在应用私有卷，下次重启或升级时须保留原选项值。没有默认账号或密码。
6. 在应用的「服务 → HTTPS 网站」确认 `webui` 地址，用 HTTPS 访问 `/setup` 并创建首个账户。如需接入 Agent，在设置页填写同一个公开 HTTPS 根地址。

| 容器 | 服务名称 | 类型 | TCP 端口 |
| --- | --- | --- | --- |
| `web` | `webui` | HTTPS 网站 | 80 |
| `server` | `backend` | 内部访问 | 18080 |
| `mysql` | `database` | 内部访问 | 3306 |
| `redis` | `cache` | 内部访问 | 6379 |

保留导入文件中的服务变量：Web 的 `EASYSHELL_SERVER_HOST=${rca_svc_server_backend}`，Server 的 `MYSQL_HOST=${rca_svc_mysql_database}` 和 `REDIS_HOST=${rca_svc_redis_cache}`。名称与容器、服务名称一一对应。数据库和缓存不设公网映射，仍使用独立自动生成的凭据。

首版 `CODE_WORKER_ENABLED=false`，不提供 JS/Python 工作流代码节点执行。云端验收覆盖认证 Agent 的 WSS 握手及重连。

## 后续版本与升级

1. 用新版本的 `verified-release-set.json` 核对构建提交、流水线和镜像 digest。按 `releases/2.0.5.json` 的格式新增一个版本清单；产品镜像按同一版本更新，MySQL、Redis 保持现有 digest，除非已有单独的数据迁移方案。保存旧清单和已发布的 RCA 版本配置，不覆盖原有版本。
2. 使用生成脚本创建同一个应用模板下的**新版本**。保持 `web`、`server`、`mysql`、`redis` 容器名称和持久卷的 `sub_path`、挂载路径不变；保留原实例选项。新的应用独立安装时应有独立卷和密钥。请在雨云测试项目确认同一项目内不同实例的卷隔离，以及平台对同一实例采用先停旧容器再启动新容器的更新方式，避免两个 MySQL 进程同时打开同一数据目录。
3. 升级前备份 MySQL 及应用持久卷（包括密钥），并验证可以恢复。用同一测试实例从上一版本升级：检查原账号、业务数据和附件、Agent 重连、HTTPS/WebSocket，以及数据库迁移完成后重启仍能读到数据。用另一个空实例验证全新安装。
4. 确认后再开放该版本和跨版本更新。若新版已执行不兼容的数据库迁移，回退时应还原升级前的数据和密钥，再使用旧镜像；不能只切回旧镜像。平台的实际升级与回退要以雨云测试项目的结果为准。

## 商店文案

EasyShell 是开源、自托管的 AI 服务器运维工作台，提供 Linux 主机管理、AI 运维对话、脚本库、知识库和可视化工作流。安装后在雨云配置 HTTPS 应用代理，通过 `/setup` 使用安装时设置的令牌创建首个账户。当前 RCA 版本不包含 JS/Python 工作流代码沙箱。
