<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**오픈소스 셀프 호스팅 AI 서버 운영 작업 공간.**

> `api-03`에서 `/var/log` 사용률이 왜 92%까지 올랐어? 근거를 보여 주고, 변경하기 전에 먼저 물어봐.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**언어**: [English](./README.md) | [简体中文](./README.zh-CN.md) | [繁體中文](./README.zh-TW.md) | 한국어 | [Русский](./README.ru.md) | [日本語](./README.ja.md)

---

[빠른 시작](#빠른-시작) · [핵심 기능](#핵심-기능) · [기술 블로그(영어)](https://easyshell.ai/blog)

## AI 채팅에서 원인 찾기

채팅에서 `api-03`을 선택합니다. 이 예에서는 사용 중인 92 GiB 가운데 `gateway/access.log` 파일 하나가 60 GiB를 차지합니다. 마지막으로 로그를 순환한 지 6일이 지났습니다. `logrotate -d` 출력에서 `/etc/logrotate.d/gateway-old`에 중복 규칙이 있는 것을 확인할 수 있습니다.

AI는 중복 규칙을 비활성화하고 로그를 순환한 뒤, 쓰기가 끝난 파일을 압축하자고 제안합니다. 수집한 근거와 제안 내용을 대조해 보세요. **Plan 모드에서 계획을 세우는 것만으로는 복구 작업을 실행할 권한이 생기지 않습니다.**

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-chat.webp" />
    <img src="docs/images/v208/light/ai-chat.webp" alt="AI 채팅에서 api-03의 디스크 사용량을 조사하는 화면" width="100%" />
  </picture><br />
  <sub>AI 채팅을 이용한 디스크 사용량 조사 예시입니다. 모든 화면은 영어로 표시되며 설명을 위해 만든 가상의 영문 데이터를 사용합니다.</sub>
</p>

## 2.0.8의 AI 운영: 같은 경보가 다시 울리면

채팅에서 운영 감시 계획을 만들고 호스트와 경보 임계값을 지정하세요. 경보가 울릴 때 AI가 작동하도록 설정하면 AI가 최신 모니터링 자료를 바탕으로 원인을 분석하고 복구 방법을 제안합니다. 승인하기 전에 대상 호스트를 확인하고 스크립트를 펼쳐 보거나 제안에 대해 질문할 수 있습니다.

- **한 번만 허용**: 이번 실행만 승인합니다. 스크립트가 정상 종료돼도 문제가 해결됐다고 단정할 수 없습니다. EasyShell은 실행 결과와 별개로 디스크 사용률을 다시 측정해 복구 전후의 값을 기록합니다. 검증된 방법은 다음 조사에 참고할 수 있지만 다시 실행하려면 새로 승인을 받아야 합니다.
- **항상 허용**: 지속적인 권한 부여가 가능한 복구 방법에 한해 재검증을 통과한 뒤부터 적용됩니다. 같은 장애가 재발했을 때 호스트 식별 정보, 스크립트 버전, 모니터링 조건이 모두 승인 범위와 일치해야 자동으로 복구할 수 있습니다. 권한은 언제든지 철회할 수 있습니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-ops.webp" />
    <img src="docs/images/v208/light/ai-ops.webp" alt="api-03을 비롯한 여러 호스트의 AI 운영 기록" width="100%" />
  </picture><br />
  <sub>운영 기록에서 장애 상태와 복구 결과를 따로 확인할 수 있습니다.</sub>
</p>

## 채팅 요청이 호스트에 전달되는 과정

**점진적 도구 탐색.** 모델은 조사가 진행되는 동안 필요한 도구를 찾아 불러옵니다. 디스크 사용량에 이어 로그 순환에 대해 질문해도 같은 세션에서 이미 선택한 도구를 계속 쓸 수 있습니다. 도구를 불러와도 실행 권한은 별도로 확인합니다.

**Server와 Agent의 역할.** Server는 실행 모드, 대상 범위, 권한, 승인 여부를 확인한 뒤 작업을 보냅니다. 각 호스트의 Go 기반 Agent는 지표를 수집하고 전달받은 작업을 실행해 출력을 돌려줍니다. 다음 근무자는 Server에 남은 실행 기록을 보고 실제로 어떤 변경이 있었는지 확인할 수 있습니다.

## 2.0.7 성능 측정: Linux 컨테이너 100개

컨테이너마다 Agent를 하나씩 실행하고 서비스 4개가 2 vCPU와 메모리 2 GiB를 공유하는 EasyShell 컨트롤러에 연결했습니다. 유휴 상태에서 18회 측정하는 동안 매번 100개 모두 온라인이었습니다. 호스트 목록 요청의 응답 시간은 P50 783밀리초, P95 1456밀리초였습니다. 읽기 전용 조회 `df -h`는 **100/100**개 대상에서 성공했고 전체 작업에 **25.917초**가 걸렸습니다. 장애 진단, 복구, 재검증 시간은 측정하지 않았습니다.

[측정 방법, 전체 보고서 및 원본 데이터 보기(영어)](https://easyshell.ai/benchmarks/easyshell-2-0-7-rca-100)

---

## 핵심 기능

### 지식 베이스

입력창의 `+` 메뉴에서 메시지별로 파일을 첨부하거나 지식 베이스, Skills, MCP 연결을 선택할 수 있습니다. MCP에서는 조건에 맞는 읽기 전용 도구만 호출할 수 있으며 설정된 승인 규칙이 적용됩니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/knowledge.webp" />
    <img src="docs/images/v208/light/knowledge.webp" alt="팀에서 공유하는 지식 베이스 목록" width="92%" />
  </picture>
</p>

### 1. 호스트 보안과 조사 근거

위험 목록에는 심각도, 관측 근거, AI 평가, 조치 이력이 남습니다. 스크립트 실행 전 확인 여부는 위험 수준과 설정에 따르며, 워크플로에 수동 승인 단계를 추가할 수 있습니다. 자세한 내용은 [SECURITY.md](./SECURITY.md)를 참고하세요.

### 2. 시각적 워크플로

캔버스에서 스크립트, 조건 분기, AI 분석, 알림, 수동 승인 단계를 조합합니다. 게시된 워크플로는 버전으로 관리되며 단계별 실행 결과를 확인할 수 있습니다. [워크플로 가이드(영어)](https://docs.easyshell.ai/guides/workflow/)를 참고하세요.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/workflows.webp" />
    <img src="docs/images/v208/light/workflows.webp" alt="디스크 용량 점검 워크플로 편집 화면" width="92%" />
  </picture>
</p>

### 3. 멀티 호스트 터미널과 파일 관리

브라우저에서 최대 10대의 호스트를 나란히 엽니다. 호스트마다 터미널과 파일 패널을 열 수 있으며, 파일 일괄 선택, 업로드·다운로드, 호스트 간 전송을 지원합니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/terminal.webp" />
    <img src="docs/images/v208/light/terminal.webp" alt="브라우저에서 연 호스트 터미널" width="92%" />
  </picture>
</p>
<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/files.webp" />
    <img src="docs/images/v208/light/files.webp" alt="여러 호스트의 파일 관리 화면" width="92%" />
  </picture>
</p>

### 4. 호스트 목록과 클러스터

표 또는 카드에서 접속 상태와 CPU, 메모리, 디스크 사용 추이를 확인합니다. 클러스터와 상태로 필터링하고, CSV로 여러 호스트를 등록하거나 호스트 에이전트를 설치하고 업데이트할 수 있습니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/hosts.webp" />
    <img src="docs/images/v208/light/hosts.webp" alt="관리 대상 호스트와 리소스 사용 현황" width="92%" />
  </picture>
</p>

**규칙 엔진.** 운영 체제, 하드웨어 용량, 호스트 태그 또는 Shell 출력으로 클러스터 멤버를 자동 분류합니다. 적용 전에 추가·제외될 호스트를 미리 보고 갱신 기록에서 실제 변경 사항을 확인할 수 있습니다. [사용 가이드(영어)](https://docs.easyshell.ai/guides/rule-engine/)

### 5. 운영 대시보드

호스트 상태, 작업, 미해결 위험, 승인 대기 건수를 한눈에 확인합니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/dashboard.webp" />
    <img src="docs/images/v208/light/dashboard.webp" alt="호스트, 작업, 위험을 보여 주는 운영 대시보드" width="92%" />
  </picture>
</p>

**Game View**로 전환하면 클러스터별 배치도에서 주의가 필요한 호스트를 찾을 수 있습니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/game-view.webp" />
    <img src="docs/images/v208/light/game-view.webp" alt="Game View에서 호스트 10대를 클러스터별로 표시하고 CPU 사용률이 높은 worker-03을 강조합니다." width="92%" />
  </picture>
</p>

### 6. AI 스크립트 어시스턴트

요구 사항을 설명하고 대상 운영 체제를 선택하면 AI가 셸 스크립트 초안이나 수정안을 작성합니다. 분할 편집기에서 작성 과정을 실시간으로 보고, 변경 내역과 요약을 검토한 뒤 라이브러리에 저장할 수 있습니다. 배포하려면 권한 확인과 필요한 승인을 거쳐야 합니다.

### 7. AI 작업 오케스트레이션

> 선택한 호스트의 디스크와 메모리 사용률을 점검하고, 80%를 넘는 항목을 표시한 뒤 해결 방법을 제안해 줘.

AI가 조사를 여러 단계로 나눕니다. 스크립트가 필요한 경우 EasyShell은 허용된 범위에서 여러 호스트에 동시에 배포할 수 있습니다. AI는 수집한 결과를 바탕으로 위험을 평가하고 조치 방법을 제안합니다.

### 8. AI 예약 점검

> **Cron → 스크립트 → AI 분석 → 지능형 알림** — AI가 출력을 분석하고 팀에 알림을 보낼지 자율적으로 결정합니다.

cron 표현식으로 점검 작업을 예약하고 내장 스크립트 라이브러리에서 스크립트를 선택하세요. EasyShell은 일정에 따라 에이전트에 스크립트를 배포하고, 출력 결과(디스크, 메모리, 서비스, 로그)를 수집하여 AI 모델로 전송해 지능형 분석을 수행하며, **AI가 결과의 심각도를 판단하여** 조치가 필요한 경우에만 알림을 푸시합니다.

**작동 방식:**
1. **구성** — cron 표현식 + 스크립트(라이브러리에서 선택 또는 직접 작성) + AI 분석 프롬프트 + 알림 규칙
2. **실행** — EasyShell이 일정에 따라 대상 에이전트에 배포
3. **분석** — 출력이 AI 모델(OpenAI / Gemini / GitHub Copilot / Custom)로 전송되어 지능형 분석 수행
4. **알림** — AI가 심각도를 평가하고 조치가 필요한 경우 봇 채널로 알림 푸시

**알림 모드:** 항상 푸시, 실패 시 푸시, 경고 시 푸시, 또는 **AI 자율 결정** — AI 모델이 출력을 평가하고 알림 필요 여부를 자율적으로 판단합니다.

**지원 봇 채널** ([구성 가이드](https://docs.easyshell.ai/configuration/bot-channels/)):

| 봇 | 상태 |
|-----|--------|
| [Telegram](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |
| [Discord](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |
| [Slack](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |
| [DingTalk (钉钉)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |
| [Feishu (飞书)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |
| [WeCom (企业微信)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 지원됨 |

### 9. 실시간 스트리밍 로그

> 모든 대상 호스트에서 스크립트 실행 과정을 실시간으로 확인하세요.

스크립트를 배포하면 EasyShell이 모든 에이전트의 출력을 실시간으로 스트리밍합니다. 색상으로 구분된 로그, 타임스탬프, 호스트별 필터링으로 문제를 즉시 발견할 수 있습니다 — 배치 작업이 완료될 때까지 기다릴 필요가 없습니다.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/tasks.webp" />
    <img src="docs/images/v208/light/tasks.webp" alt="작업 센터: 진행 상황, 실행 결과, 승인 대기" width="92%" />
  </picture>
</p>

감사 로그에서는 작업 실행, 승인, 위험 조치의 담당자, 대상 및 결과를 확인할 수 있습니다.

---

## 빠른 시작

### RainYun에서 EasyShell 사전 설치

RainYun 서버를 주문할 때 사전 설치 소프트웨어로 EasyShell을 선택할 수 있습니다. 최소 권장 사양은 **vCPU 2개, 메모리 2GB(2C2G)**입니다. 아래 버튼은 추천 링크입니다.

[![RainYun에서 EasyShell 배포](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://www.rainyun.com/MTg5Mjcw_)

### Linux에 설치하기

새 Linux 호스트에서 다음 명령을 실행하세요.

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

설치가 끝나면 비공개 터미널에서 `easyshell token`으로 일회용 설정 토큰을 확인하고 `http://localhost:18880/setup`에서 첫 계정을 만드세요. 기본 계정은 없습니다.

### Docker Compose로 직접 배포하기

```bash
git clone https://github.com/easyshell-ai/easyshell.git
cd easyshell
cp .env.example .env      # 필요시 .env 수정
docker compose up -d
```

로컬 빌드가 필요 없습니다 — 사전 빌드된 이미지가 [Docker Hub](https://hub.docker.com/u/laolupaojiao)에서 자동으로 풀링됩니다.

새 배포는 `http://localhost:18880/setup`에서 초기 설정 토큰과 직접 정한 사용자 이름·비밀번호로 첫 계정을 만든 뒤 로그인합니다. `init-secrets`는 토큰을 비공개 secrets 볼륨의 `/secrets/setup_token`(권한 `0600`)에 저장하고 비공개 `server.env`로 전달하며, 로그나 일반 시스템 설정에 기록하지 않습니다. 보호된 `.env`의 `EASYSHELL_SETUP_TOKEN`으로 지정할 수도 있습니다. 녹화와 화면 공유를 끈 개인 터미널에서만 확인하고 로그·채팅에 복사하지 마세요. 자세한 절차는 [영문 안내](README.md)를 참고하세요. 업그레이드는 기존 계정을 유지하며 초기 설정을 다시 열거나 기본 계정을 재생성하지 않습니다. 모든 계정이 비활성화되면 운영자의 명시적 복구가 필요합니다.

> **GHCR을 대신 사용하고 싶으신가요?** `.env`에서 설정하세요:
> ```
> EASYSHELL_SERVER_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-server:latest
> EASYSHELL_WEB_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-web:latest
> ```

> **개발자이신가요? 소스에서 빌드하기:**
> ```bash
> docker compose -f docker-compose.build.yml up -d
> ```

---

## 전체 기능 세트

| 카테고리 | 기능 |
|----------|----------|
| **AI 지능** | AI 스크립트 어시스턴트(생성 / 수정 / diff / 요약), AI 작업 오케스트레이션(다단계 계획, 병렬 실행, 분석), AI 예약 점검(Cron 기반, AI 출력 분석, 지능형 알림 결정, 멀티채널 봇 푸시), AI 채팅, 점검 보고서, 운영 승인 |
| **운영** | 스크립트 라이브러리, 일괄 실행, 실시간 스트리밍 로그, 파일 관리자가 포함된 웹 SSH 터미널, **워크플로 엔진**(시각적 DAG 캔버스, 노드 간 파라미터 전달, 실패 정책, 사용자 승인, 실행 모니터링) |
| **인프라** | 호스트 관리, 실시간 모니터링, 클러스터 그룹화, 에이전트 자동 배포 |
| **관리** | 사용자 관리, 시스템 구성, AI 모델 설정(OpenAI / Gemini / Copilot / Custom), 위험 제어 |
| **플랫폼** | 다국어 지원, 다크/라이트 테마, 반응형 디자인, 감사 로깅 |

---

## 아키텍처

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

## 기술 스택

| 구성 요소 | 기술 |
|-----------|-----------|
| 서버 | Java 17, Spring Boot 4.2, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| 에이전트 | Go 1.26, 단일 바이너리, 런타임 의존성 없음 |
| 웹 | React 19, TypeScript, Vite 8, Ant Design 6 |
| 데이터베이스 | MySQL 8.4 |
| 캐시 | Redis 7 |

## 프로젝트 구조

```
easyshell/
├── easyshell-server/           # 중앙 관리 서버 (Java / Spring Boot)
├── easyshell-agent/            # 에이전트 클라이언트 (Go, 단일 바이너리)
├── easyshell-web/              # 웹 프론트엔드 (React + Ant Design)
├── docker-compose.yml          # 프로덕션 배포 (사전 빌드 이미지 풀링)
├── docker-compose.build.yml    # 개발 환경 (소스에서 로컬 빌드)
├── Dockerfile.server           # 서버 + 에이전트 멀티 스테이지 빌드
├── Dockerfile.web              # 웹 프론트엔드 멀티 스테이지 빌드
├── .github/workflows/          # CI/CD: Docker 이미지 빌드 및 게시
└── .env.example                # 환경 설정 템플릿
```

## 문서

**[docs.easyshell.ai](https://docs.easyshell.ai)**를 방문하여 다음 내용을 확인하세요:

- 설치 및 배포 가이드
- 시작하기 워크스루
- 구성 레퍼런스
- 개발 가이드

## 커뮤니티

[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

지식 공유, 토론 및 업데이트를 위해 Discord 커뮤니티에 참여하세요:
**[https://discord.gg/akQqRgNB6t](https://discord.gg/akQqRgNB6t)**

## 스타 추이

<a href="https://www.star-history.com/?type=date&amp;repos=easyshell-ai%2Feasyshell">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date&amp;theme=dark" />
    <img src="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date" alt="EasyShell GitHub 스타 수 추이 그래프" />
  </picture>
</a>

## 라이선스

이 프로젝트는 [MIT 라이선스](./LICENSE)에 따라 라이선스가 부여됩니다.
