<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**開源、自架的 AI 伺服器維運工作台。**

問一句，帶著證據做決定。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**語言**: [English](./README.md) | [简体中文](./README.zh-CN.md) | 繁體中文 | [한국어](./README.ko.md) | [Русский](./README.ru.md) | [日本語](./README.ja.md)

---

## 為什麼選擇 EasyShell？

EasyShell 適合管理多台 Linux 伺服器的維運與 DevOps 團隊。從 AI 對話開始排查，結合主機狀態、巡檢報告和可重複使用的腳本判斷下一步。任務結果和核准紀錄保留在工作台，方便後續追蹤與交接。

<p align="center">
  <img src="docs/images/ai-chat.png" alt="EasyShell AI 對話調查 db-prod-01 磁碟成長：工具呼叫、子 Agent、任務清單、人工核准與專案筆記" width="100%" />
</p>

---

## 核心功能

### 知識庫

<p align="center">
  <img src="docs/images/knowledge-library-zh-TW.png" alt="EasyShell 知識庫介面，顯示團隊共用知識庫和故障排查手冊中的示範條目" width="92%" />
</p>

### 1. 主機安全與風險證據

主機安全台帳保留風險等級、觀測證據、AI 評估與處置紀錄。腳本執行依風險與設定決定是否需要確認；工作流可加上人工核准步驟。詳見 [SECURITY.md](./SECURITY.md)。

<p align="center">
  <img src="docs/images/security.png" alt="主機風險台帳與處置狀態" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding.png" alt="風險詳情：目標主機、AI 評估和修復計畫" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding-evidence.png" alt="觀測證據、驗證結果與處置紀錄" width="92%" />
</p>

### 2. 視覺化工作流

在畫布上組合腳本、條件分支、AI 分析、通知與人工核准。已發布的工作流有版本，執行結果可依步驟查閱。詳見[工作流指南](https://docs.easyshell.ai/zh-cn/guides/workflow/)（簡體中文）。

<p align="center">
  <img src="docs/images/workflows.png" alt="工作流編輯器：發布流程中的人工核准與健康檢查分支" width="92%" />
</p>

### 3. 多主機終端機與檔案管理

在瀏覽器並排開啟最多十台主機。每台主機都有獨立的終端機和檔案面板，支援批次選取、上傳下載與跨主機傳輸。

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="並排開啟的多主機終端機" width="92%" />
</p>
<p align="center">
  <img src="docs/images/file-workspace.png" alt="多主機檔案工作台與批次選取" width="92%" />
</p>

### 4. 主機清單與叢集

在表格或卡片中查看主機的連線狀態、CPU、記憶體與磁碟趨勢。可依叢集和狀態篩選、使用 CSV 批次匯入，並管理主機 Agent 的部署與升級。

<p align="center">
  <img src="docs/images/host-management.png" alt="主機清單、叢集篩選和資源趨勢" width="92%" />
</p>
<p align="center">
  <img src="docs/images/clusters.png" alt="叢集成員、上線狀態與資源概況" width="92%" />
</p>

**規則引擎。** 依作業系統、硬體容量、主機標籤或 Shell 輸出更新叢集成員。先預覽成員增減，再從重新整理記錄確認實際變更。[查看使用指南（簡體中文）](https://docs.easyshell.ai/zh-cn/guides/rule-engine/)。

### 5. 儀表板與 Game View

查看整體主機狀態、任務和待處置風險，或切換至 Game View 找出各叢集需要關注的主機。

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="維運儀表板：主機狀態、任務與風險" width="92%" />
</p>
<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="Game View 的主機與叢集配置" width="92%" />
</p>

### 6. AI 腳本助手

> 描述您的需求。AI 撰寫腳本。審核差異。一鍵套用。

AI 腳本工作台是一個雙面板編輯器，您可以用自然語言描述需求，AI 會針對您選擇的作業系統生成（或修改）Shell 腳本。即時串流顯示腳本撰寫過程，內建的差異檢視器會標示出變動之處，摘要分頁則會以您的語言解釋修改內容。

<p align="center">
  <img src="docs/images/script-library.png" alt="腳本庫：可重複使用的腳本與範本" width="92%" />
</p>

**運作方式：**
1. **描述** —— 用自然語言描述需求，選擇目標作業系統
2. **生成** —— AI 即時串流生成生產環境等級的腳本
3. **審核** —— 內建差異檢視器標示所有變動；摘要分頁解釋修改內容
4. **套用** —— 一鍵儲存至腳本庫或立即下發執行

### 7. AI 任務編排

> 「檢查所有主機的磁碟與記憶體，標記任何超過 80% 的項目，並建議修復方案。」—— 完成。

AI 對話介面讓您能下達高層級的運維目標。AI 會將目標分解為多步驟執行計畫（探索 → 分析 → 報告），將腳本分發至目標主機，收集結果，並在單次對話中提供包含風險評估與行動建議的結構化分析。

**運作方式：**
1. **指令** —— 在 AI 對話中描述高層級運維目標（如「檢查所有主機磁碟使用率」）
2. **規劃** —— AI 將目標拆解為多步驟執行計畫（探索 → 分析 → 報告）
3. **執行** —— 腳本並行分發至目標主機，結果自動收集
4. **報告** —— AI 生成包含風險評估與行動建議的結構化分析報告

### 8. AI 定時巡檢

> **定時任務 → 腳本執行 → AI 智慧分析 → 智能告警** —— AI 分析輸出結果並自主決策是否告警。

透過 Cron 運算式排程巡檢任務，並從內建腳本庫中選擇腳本。EasyShell 按排程將腳本分發至 Agent，收集輸出結果（磁碟、記憶體、服務、日誌），發送至 AI 模型進行智慧分析，**由 AI 判斷是否需要告警** —— 只在真正需要關注時才推送通知。

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="AI 定時巡檢 —— 基於 Cron 的定時任務，AI 智慧分析輸出並自主決策告警" width="90%" />
</p>

**運作方式：**
1. **設定** —— Cron 運算式 + 腳本（從腳本庫選擇或自訂）+ AI 分析提示詞 + 通知規則
2. **執行** —— EasyShell 按排程將任務分發至目標 Agent
3. **分析** —— 輸出結果發送至 AI 模型（OpenAI / Gemini / GitHub Copilot / 自訂）進行智慧分析
4. **通知** —— AI 評估嚴重程度，在需要時透過機器人頻道推送告警

**通知模式：** 始終推送、失敗時推送、警告時推送、或 **AI 自主決策** —— AI 模型評估輸出內容並自主判斷是否需要告警。

**支援的機器人頻道** ([設定指南](https://docs.easyshell.ai/configuration/bot-channels/)):

| 機器人 | 狀態 |
|-----|--------|
| [Telegram](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |
| [Discord](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |
| [Slack](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |
| [釘釘 (DingTalk)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |
| [飛書 (Feishu)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |
| [企業微信 (WeCom)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 已支援 |

### 9. 即時串流日誌

> 即時觀察腳本在所有目標主機上的執行過程。

當您下發腳本時，EasyShell 會從每個 Agent 即時串流輸出內容。彩色日誌、時間戳記和依主機篩選功能，讓您能立即發現問題 —— 無需再等待批次任務完成。

<p align="center">
  <img src="docs/images/task-center.png" alt="任務中心：執行進度、結果與待核准任務" width="92%" />
</p>

在稽核日誌查看任務下發、核准及風險處置的操作人、目標和結果。

<p align="center">
  <img src="docs/images/audit-log.png" alt="稽核日誌：操作人、操作、目標和結果" width="92%" />
</p>

---

## 快速開始

### 雨雲一鍵部署

透過雨雲雲端應用商店的範本部署 EasyShell，無需自行設定 Docker。下方按鈕包含推薦連結。

[![在雨雲部署 EasyShell](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://app.rainyun.com/apps/rca/store/8220?ref=MTg5Mjcw)

### 使用 Docker Compose 自託管

```bash
git clone https://github.com/easyshell-ai/easyshell.git
cd easyshell
cp .env.example .env      # 按需編輯 .env
docker compose up -d
```

無需本地端建構 —— 系統會自動從 [Docker Hub](https://hub.docker.com/u/laolupaojiao) 拉取預建構的映像檔。

新部署開啟 `http://localhost:18880/setup`，輸入部署初始化憑據，自訂使用者名稱和密碼建立首個帳號，再登入。`init-secrets` 將憑據保存於私有 secrets 卷的 `/secrets/setup_token`（權限 `0600`），透過私有 `server.env` 傳入，不寫入日誌或一般系統設定；亦可在受保護的 `.env` 設定 `EASYSHELL_SETUP_TOKEN`。僅在關閉錄影與螢幕共享的私密終端查看，不要貼入日誌或聊天；操作詳見[簡體中文說明](README.zh-CN.md)。升級保留既有帳號，不重開初始化、不重建預設帳號；全部帳號停用時須由部署者明確復原。

> **想改用 GHCR？** 在 `.env` 中設定：
> ```
> EASYSHELL_SERVER_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-server:latest
> EASYSHELL_WEB_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-web:latest
> ```

> **開發者？從原始碼建構：**
> ```bash
> docker compose -f docker-compose.build.yml up -d
> ```

---

## 完整功能集

| 類別 | 功能 |
|----------|----------|
| **AI 智慧** | AI 腳本助手（生成 / 修改 / 差異比對 / 摘要）、AI 任務編排（多步驟計畫、並行執行、分析）、AI 定時巡檢（Cron 定時、AI 輸出分析、智能告警決策、多頻道機器人推送）、AI 對話、巡檢報告、操作審批 |
| **運維操作** | 腳本庫、批次執行、即時串流日誌、整合檔案管理員的 Web SSH 終端機、**工作流引擎**（視覺化 DAG 畫布、節點傳參、失敗策略、人工核准、執行監控） |
| **基礎設施** | 主機管理、即時監控、叢集分組、Agent 自動部署 |
| **系統管理** | 使用者管理、系統設定、AI 模型設定（OpenAI / Gemini / Copilot / 自訂）、風險控制 |
| **平台特性** | 多語系（英 / 中）、深色/淺色主題、響應式設計、審計日誌 |

---

## 系統架構

```
┌──────────────┐       HTTP/WS        ┌──────────────────┐
│  EasyShell   │◄─────────────────────►│   EasyShell      │
│    Agent     │  註冊 / 心跳跳動      │      伺服器      │
│  (Go 1.24)  │  腳本執行 / 日誌     │ (Spring Boot 3.5)│
└──────────────┘                       └────────┬─────────┘
                                                │
                                       ┌────────┴─────────┐
                                       │   EasyShell Web   │
                                       │ (React + Ant Design)│
                                       └──────────────────┘
```

## 技術棧

| 組件 | 技術 |
|-----------|-----------|
| 伺服器 | Java 17, Spring Boot 3.5, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| Agent | Go 1.24, 單一二進位檔案, 零執行時依賴 |
| 網頁前端 | React 19, TypeScript, Vite 7, Ant Design 6 |
| 資料庫 | MySQL 8.0 |
| 快取 | Redis 7 |

## 專案結構

```
easyshell/
├── easyshell-server/           # 中央管理伺服器 (Java / Spring Boot)
├── easyshell-agent/            # Agent 用戶端 (Go, 單一二進位檔案)
├── easyshell-web/              # Web 前端 (React + Ant Design)
├── docker-compose.yml          # 生產部署 (拉取預建構映像檔)
├── docker-compose.build.yml    # 開發環境 (從原始碼本地建構)
├── Dockerfile.server           # Server + Agent 多階段建構
├── Dockerfile.web              # Web 前端多階段建構
├── .github/workflows/          # CI/CD: 建構與發佈 Docker 映像檔
└── .env.example                # 環境變數設定範本
```

## 說明文件

請瀏覽 **[docs.easyshell.ai](https://docs.easyshell.ai)** 取得：

- 安裝與部署指南
- 快速入門導覽
- 設定參考手冊
- 開發指南

## 社群

[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

加入我們的 Discord 社群以獲取支援、參與討論與追蹤更新：
**[https://discord.gg/akQqRgNB6t](https://discord.gg/akQqRgNB6t)**

## Star 趨勢

<a href="https://www.star-history.com/?type=date&amp;repos=easyshell-ai%2Feasyshell">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date&amp;theme=dark" />
    <img src="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date" alt="EasyShell GitHub Star 趨勢圖" />
  </picture>
</a>

## 授權條款

本專案採用 [MIT 授權條款](./LICENSE)。
