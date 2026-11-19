# Code 执行核心与 Lite Sandbox

## 当前 Lite 默认入口（2026-11-13）

Lite 使用 [lite/Dockerfile](lite/Dockerfile) 构建独立 Sandbox 容器：Python 监督服务为每次请求创建全新受限 Graal JVM，固定入口、空子进程环境、进程组回收；不在 Server JVM 或宿主 shell 执行 guest。标准与源码 Compose 自动接线，使用专用内网和独立 `sandbox_secrets` 卷中的 API key 文件，不公开端口、不挂 Docker socket 或业务秘密卷，默认 guest 禁网。

默认并发 2、可配置 1..16、等待队列 8 和 2 秒排队期限；容器总预算 2GiB/2CPU/PID256，每 JVM heap 256MiB。heap 不等于 RSS，容器总量不是逐任务硬内存限额；提高并发须一起评估资源，不能声称默认预算保证 16 路任意负载。Graal 禁 host/IO/environment/process/thread/native，超时使用 `context.close(true)` 并由监督进程兜底，取消须确认回收，UNKNOWN 不重派。共享 UID/内核也不保证抵御 JVM/Graal 逃逸后影响同容器监督服务。

当前说明以 [Lite架构](../docs/lite-code-sandbox-architecture.md)、[部署](../docs/lite-code-sandbox-deployment.md)、[独立验收](../docs/lite-code-sandbox-verification.md)为准。后续测试环境已接入 Lite，保留原数据和演示工作流 16/17/18，见[测试环境更新](../docs/lite-sandbox-test-environment.md)。独立运行与测试环境回执不证明从零联网多阶段构建、整个产品 Compose fresh/upgrade 或物理宿主冷启动。

## 构建与测试

```bash
./gradlew clean test installDist exportResources \
  --dependency-verification strict -I gradle/locking.init.gradle
python3 -B -m unittest discover -s lite -t . -p 'test*.py'
docker build -f lite/Dockerfile .
```

Lite 镜像只复制 `lite/supervisor.py`、`lite/entrypoint.py`、`lite/healthcheck.py` 和 Java worker 的库与资源；Gradle 锁定初始化脚本位于 `gradle/locking.init.gradle`。

## Hardened 历史实现

旧 Hardened 实现（逐任务容器、systemd 服务、mTLS、独立 reaper 与发布清单）已完整备份在 `archive/hardened-code-worker` 分支（`2f809f9`），不再维护，也不是 Lite 的默认前提。Server 端只支持 `lite` 后端；显式配置 `hardened` 会启动失败。
