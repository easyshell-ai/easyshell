<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**오픈소스 셀프 호스팅 AI 서버 운영 작업 공간.**

질문으로 시작하고, 근거를 바탕으로 결정하세요.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**언어**: [English](./README.md) | [简体中文](./README.zh-CN.md) | [繁體中文](./README.zh-TW.md) | 한국어 | [Русский](./README.ru.md) | [日本語](./README.ja.md)

---

## 왜 EasyShell인가?

EasyShell은 여러 Linux 서버를 관리하는 운영 및 DevOps 팀을 위한 작업 공간입니다. AI 채팅으로 조사를 시작하고 호스트 상태, 점검 보고서, 재사용 가능한 스크립트를 바탕으로 다음 조치를 결정합니다. 작업 결과와 승인 기록은 후속 조사와 인수인계에 활용할 수 있습니다.

<p align="center">
  <img src="docs/images/ai-chat.png" alt="도구 호출, 하위 에이전트, 작업 목록, 승인, 프로젝트 노트로 db-prod-01의 디스크 증가를 조사하는 EasyShell AI 채팅" width="100%" />
</p>

---

## 핵심 기능

### 지식 베이스

<p align="center">
  <img src="docs/images/knowledge-library-en.png" alt="공유 라이브러리와 장애 대응 절차 예시가 표시된 EasyShell 지식 베이스" width="92%" />
</p>

### 1. 호스트 보안과 조사 근거

위험 목록에는 심각도, 관측 근거, AI 평가, 조치 이력이 남습니다. 스크립트 실행 전 확인 여부는 위험 수준과 설정에 따르며, 워크플로에 수동 승인 단계를 추가할 수 있습니다. 자세한 내용은 [SECURITY.md](./SECURITY.md)를 참고하세요.

<p align="center">
  <img src="docs/images/security.png" alt="호스트 보안 위험 목록과 조치 상태" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding.png" alt="위험 상세: 대상 호스트, AI 평가, 해결 계획" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding-evidence.png" alt="관측 근거, 검증 결과, 조치 이력" width="92%" />
</p>

### 2. 시각적 워크플로

캔버스에서 스크립트, 조건 분기, AI 분석, 알림, 수동 승인 단계를 조합합니다. 게시된 워크플로는 버전으로 관리되며 단계별 실행 결과를 확인할 수 있습니다. [워크플로 가이드(영어)](https://docs.easyshell.ai/guides/workflow/)를 참고하세요.

<p align="center">
  <img src="docs/images/workflows.png" alt="승인 단계와 상태 점검 분기가 있는 배포 워크플로 편집기" width="92%" />
</p>

### 3. 멀티 호스트 터미널과 파일 관리

브라우저에서 최대 10대의 호스트를 나란히 엽니다. 호스트마다 터미널과 파일 패널을 열 수 있으며, 파일 일괄 선택, 업로드·다운로드, 호스트 간 전송을 지원합니다.

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="여러 호스트의 터미널을 나란히 표시하는 작업 공간" width="92%" />
</p>
<p align="center">
  <img src="docs/images/file-workspace.png" alt="호스트별 파일 목록과 다중 선택" width="92%" />
</p>

### 4. 호스트 목록과 클러스터

표 또는 카드에서 접속 상태와 CPU, 메모리, 디스크 사용 추이를 확인합니다. 클러스터와 상태로 필터링하고, CSV로 여러 호스트를 등록하거나 호스트 에이전트를 설치하고 업데이트할 수 있습니다.

<p align="center">
  <img src="docs/images/host-management.png" alt="필터와 리소스 추이가 표시된 호스트 목록" width="92%" />
</p>
<p align="center">
  <img src="docs/images/clusters.png" alt="클러스터별 호스트 수, 접속 상태, 리소스 요약" width="92%" />
</p>

**규칙 엔진.** 운영 체제, 하드웨어 용량, 호스트 태그 또는 Shell 출력으로 클러스터 멤버를 자동 분류합니다. 적용 전에 추가·제외될 호스트를 미리 보고 갱신 기록에서 실제 변경 사항을 확인할 수 있습니다. [사용 가이드(영어)](https://docs.easyshell.ai/guides/rule-engine/)

### 5. 대시보드와 Game View

호스트 상태, 작업, 미해결 위험을 한눈에 확인합니다. Game View에서는 주의가 필요한 호스트를 클러스터별로 파악할 수 있습니다.

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="호스트, 작업, 위험을 보여 주는 운영 대시보드" width="92%" />
</p>
<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="호스트와 클러스터의 배치를 보여 주는 Game View" width="92%" />
</p>

### 6. AI 스크립트 어시스턴트

> 원하는 내용을 설명하세요. AI가 스크립트를 작성합니다. 차이점을 검토하고 클릭 한 번으로 적용하세요.

AI 스크립트 워크벤치는 일상 언어로 요구사항을 설명하면 AI가 대상 OS에 맞는 쉘 스크립트를 생성하거나 수정해 주는 분할 패널 에디터입니다. 실시간 스트리밍으로 스크립트가 작성되는 과정을 볼 수 있으며, 내장된 diff 뷰가 변경 사항을 정확히 하이라이트합니다. 요약 탭에서는 수정된 내용을 한국어로 설명해 줍니다.

<p align="center">
  <img src="docs/images/script-library.png" alt="재사용 가능한 스크립트와 템플릿 라이브러리" width="92%" />
</p>

**작동 방식:**
1. **설명** — 일상 언어로 요구사항을 작성하고 대상 OS를 선택
2. **생성** — AI가 운영 환경에 즉시 적용 가능한 스크립트를 실시간으로 생성
3. **검토** — 내장 diff 뷰가 모든 변경 사항을 하이라이트하고 요약 탭이 수정 내용을 설명
4. **적용** — 클릭 한 번으로 스크립트 라이브러리에 저장하거나 즉시 배포

### 7. AI 작업 오케스트레이션

> "모든 호스트의 디스크와 메모리를 점검하고, 80%가 넘는 항목을 표시한 뒤 해결 방법을 제안해 줘." — 완료.

AI 채팅 인터페이스를 통해 높은 수준의 운영 목표를 전달할 수 있습니다. AI는 이를 다단계 실행 계획(탐색 → 분석 → 보고)으로 분해하고, 대상 호스트에 스크립트를 배포하고, 결과를 수집하며, 위험 평가와 실행 가능한 권장 사항이 포함된 구조화된 분석을 단 한 번의 대화로 제공합니다.

**작동 방식:**
1. **지시** — AI 채팅에서 높은 수준의 목표를 설명 (예: "모든 호스트의 디스크 점검")
2. **계획** — AI가 목표를 다단계 실행 계획으로 분해 (탐색 → 분석 → 보고)
3. **실행** — 스크립트가 대상 호스트에 병렬로 배포되고 결과가 자동으로 수집
4. **보고** — AI가 위험 평가와 실행 가능한 권장 사항을 포함한 구조화된 분석을 제공

### 8. AI 예약 점검

> **Cron → 스크립트 → AI 분석 → 지능형 알림** — AI가 출력을 분석하고 팀에 알림을 보낼지 자율적으로 결정합니다.

cron 표현식으로 점검 작업을 예약하고 내장 스크립트 라이브러리에서 스크립트를 선택하세요. EasyShell은 일정에 따라 에이전트에 스크립트를 배포하고, 출력 결과(디스크, 메모리, 서비스, 로그)를 수집하여 AI 모델로 전송해 지능형 분석을 수행하며, **AI가 결과의 심각도를 판단하여** 조치가 필요한 경우에만 알림을 푸시합니다.

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="AI 예약 점검 — Cron 기반 작업으로 AI가 출력을 분석하고 지능형 알림을 결정" width="90%" />
</p>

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
  <img src="docs/images/task-center.png" alt="작업 센터: 진행 상황, 실행 결과, 승인 대기" width="92%" />
</p>

감사 로그에서는 작업 실행, 승인, 위험 조치의 담당자, 대상 및 결과를 확인할 수 있습니다.

<p align="center">
  <img src="docs/images/audit-log.png" alt="담당자, 작업, 대상, 결과를 보여 주는 감사 로그" width="92%" />
</p>

---

## 빠른 시작

### RainYun 원클릭 배포

Docker를 직접 설정하지 않고 RainYun 클라우드 앱 스토어에서 EasyShell을 배포할 수 있습니다. 아래 버튼에는 추천 링크가 포함되어 있습니다.

[![RainYun에서 EasyShell 배포](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://app.rainyun.com/apps/rca/store/8220?ref=MTg5Mjcw)

### Docker Compose로 자체 호스팅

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
| **플랫폼** | 다국어 지원(EN / ZH), 다크/라이트 테마, 반응형 디자인, 감사 로깅 |

---

## 아키텍처

```
┌──────────────┐       HTTP/WS        ┌──────────────────┐
│  EasyShell   │◄─────────────────────►│   EasyShell      │
│    Agent     │  register / heartbeat │     Server       │
│  (Go 1.24)  │  script exec / logs   │ (Spring Boot 3.5)│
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
| 서버 | Java 17, Spring Boot 3.5, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| 에이전트 | Go 1.24, 단일 바이너리, 런타임 의존성 없음 |
| 웹 | React 19, TypeScript, Vite 7, Ant Design 6 |
| 데이터베이스 | MySQL 8.0 |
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
