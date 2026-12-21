<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**開源、自架的 AI 伺服器維運工作台。**

> `api-03` 上的 `/var/log` 使用率怎麼升到了 92%？先查明原因，有任何變更都要先問我。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**語言**: [English](./README.md) | [简体中文](./README.zh-CN.md) | 繁體中文 | [한국어](./README.ko.md) | [Русский](./README.ru.md) | [日本語](./README.ja.md)

---

[快速開始](#快速開始) · [核心功能](#核心功能) · [技術部落格（英文）](https://easyshell.ai/blog)

## 在 AI 對話中找出原因

在對話中選取 `api-03`。以這次的調查為例，`/var/log` 已用掉 92 GiB，光是 `gateway/access.log` 就占了 60 GiB，而且已經六天沒輪替了。從 `logrotate -d` 的輸出可以看到，`/etc/logrotate.d/gateway-old` 裡有一條重複的規則。

AI 建議停用重複的規則、輪替日誌，再壓縮已關閉的舊檔。您可以對照調查結果，逐項檢視這份建議。**使用 Plan 模式規劃處理步驟，並不代表您已授權執行修復。**

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-chat.webp" />
    <img src="docs/images/v208/light/ai-chat.webp" alt="在 AI 對話中調查 api-03 的磁碟使用量" width="100%" />
  </picture><br />
  <sub>AI 對話中的磁碟用量調查。所有截圖皆使用英文介面與模擬產生的英文範例資料。</sub>
</p>

## 2.0.8 的 AI 維運：同樣的警示再次出現時

在對話中建立維運計畫，指定主機和警示門檻。啟用 AI 喚醒後，警示一觸發，AI 就會依據最新的監控資料分析原因、提出修復方案。您可以先確認目標主機，展開腳本看它會處理哪些檔案，或針對方案提問，再決定是否核准。

- **允許一次**：只核准這次執行。腳本成功結束，不代表問題已經解決。EasyShell 會獨立複測，重新取樣並記錄修復前後的使用率。通過複測的方案可留作經驗，下次執行仍需授權。
- **一律允許**：只有符合條件的方案才能取得長期授權，而且要等複測通過後才生效。同一問題再次發生時，主機身分、腳本版本及監控條件都必須與授權內容相符，才能自動修復。您隨時可以撤銷授權。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-ops.webp" />
    <img src="docs/images/v208/light/ai-ops.webp" alt="api-03 等主機的 AI 維運紀錄" width="100%" />
  </picture><br />
  <sub>維運紀錄分別列出事件狀態與修復結果。</sub>
</p>

## 從對話到主機的分工

**漸進式工具探索。** 模型會隨著調查進度尋找並載入所需工具。從磁碟用量追問到日誌輪替時，這段對話會保留已選取的工具，視需要再載入其他工具。找得到工具，不代表有權執行操作。

**Server 與 Agent。** Server 會先檢查執行模式、目標範圍、權限與核准狀態，再派送任務。主機上的 Go Agent 負責收集指標、執行收到的任務並回傳輸出。交班時，下一位值班人員可以從 Server 保存的執行紀錄核對實際變更。

## 2.0.7 效能測試：100 個 Linux 容器

EasyShell 主控端的四個服務共用 2 個 vCPU 和 2 GiB 記憶體，另外連接 100 個容器，每個容器各執行一個 Agent。閒置期間共取樣 18 次，每次 100 個 Agent 都在線上。主機清單的請求延遲為 P50 783 毫秒、P95 1456 毫秒。唯讀查詢 `df -h` 在 **100/100** 個目標上成功，整項任務耗時 **25.917 秒**。這項測試不包含診斷、修復與複測時間。

[查看測試方法、完整報告及原始資料（英文）](https://easyshell.ai/benchmarks/easyshell-2-0-7-rca-100)

---

## 核心功能

### 知識庫

從輸入框的 `+` 選單附加檔案，或為單則訊息選取知識庫、Skills 和 MCP 連線。MCP 僅可呼叫符合條件的唯讀工具，並須遵守已設定的核准規則。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/knowledge.webp" />
    <img src="docs/images/v208/light/knowledge.webp" alt="團隊共用的知識庫清單" width="92%" />
  </picture>
</p>

### 1. 主機安全與風險證據

主機安全台帳保留風險等級、觀測證據、AI 評估與處置紀錄。腳本執行依風險與設定決定是否需要確認；工作流可加上人工核准步驟。詳見 [SECURITY.md](./SECURITY.md)。

### 2. 視覺化工作流

在畫布上組合腳本、條件分支、AI 分析、通知與人工核准。已發布的工作流有版本，執行結果可依步驟查閱。詳見[工作流指南](https://docs.easyshell.ai/zh-cn/guides/workflow/)（簡體中文）。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/workflows.webp" />
    <img src="docs/images/v208/light/workflows.webp" alt="工作流編輯器中的磁碟容量檢查流程" width="92%" />
  </picture>
</p>

### 3. 多主機終端機與檔案管理

在瀏覽器並排開啟最多十台主機。每台主機都有獨立的終端機和檔案面板，支援批次選取、上傳下載與跨主機傳輸。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/terminal.webp" />
    <img src="docs/images/v208/light/terminal.webp" alt="瀏覽器中的主機終端機" width="92%" />
  </picture>
</p>
<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/files.webp" />
    <img src="docs/images/v208/light/files.webp" alt="多主機檔案工作台" width="92%" />
  </picture>
</p>

### 4. 主機清單與叢集

在表格或卡片中查看主機的連線狀態、CPU、記憶體與磁碟趨勢。可依叢集和狀態篩選、使用 CSV 批次匯入，並管理主機 Agent 的部署與升級。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/hosts.webp" />
    <img src="docs/images/v208/light/hosts.webp" alt="受管主機與資源使用概況" width="92%" />
  </picture>
</p>

**規則引擎。** 依作業系統、硬體容量、主機標籤或 Shell 輸出更新叢集成員。先預覽成員增減，再從重新整理記錄確認實際變更。[查看使用指南（簡體中文）](https://docs.easyshell.ai/zh-cn/guides/rule-engine/)。

### 5. 維運儀表板

在儀表板上查看主機狀態、任務、尚未處理的風險與待核准事項。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/dashboard.webp" />
    <img src="docs/images/v208/light/dashboard.webp" alt="維運儀表板：主機狀態、任務與風險" width="92%" />
  </picture>
</p>

也可以切換到 **Game View**，從配置圖找出各叢集中需要留意的主機。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/game-view.webp" />
    <img src="docs/images/v208/light/game-view.webp" alt="Game View 按叢集顯示 10 台主機，並標示 CPU 使用率偏高的 worker-03。" width="92%" />
  </picture>
</p>

### 6. AI 腳本助手

描述需求並選取作業系統，AI 就會在雙欄編輯器中即時起草或修改 Shell 腳本。檢視差異與摘要後，可將腳本存入腳本庫，或在通過權限檢查和必要的核准後派送執行。

### 7. AI 任務編排

> 檢查所選主機的磁碟與記憶體，標出使用率超過 80% 的項目，並提出處理建議。

AI 會把調查拆成幾個步驟。若需要執行腳本，EasyShell 可在授權範圍內同時派送到多台主機，再由 AI 彙整結果、評估風險並提出建議。

### 8. AI 定時巡檢

> **定時任務 → 腳本執行 → AI 智慧分析 → 智能告警** —— AI 分析輸出結果並自主決策是否告警。

透過 Cron 運算式排程巡檢任務，並從內建腳本庫中選擇腳本。EasyShell 按排程將腳本分發至 Agent，收集輸出結果（磁碟、記憶體、服務、日誌），發送至 AI 模型進行智慧分析，**由 AI 判斷是否需要告警** —— 只在真正需要關注時才推送通知。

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
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/tasks.webp" />
    <img src="docs/images/v208/light/tasks.webp" alt="任務中心：執行進度、結果與待核准任務" width="92%" />
  </picture>
</p>

在稽核日誌查看任務下發、核准及風險處置的操作人、目標和結果。

---

## 快速開始

### 在雨雲預裝 EasyShell

購買雨雲伺服器時，可在「作業系統與預裝軟體」中勾選 EasyShell，建議至少選用 **2 核心、2 GB 記憶體（2C2G）**。下方按鈕為推薦連結。

[![在雨雲部署 EasyShell](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://www.rainyun.com/MTg5Mjcw_)

### 在 Linux 上自行架設

在全新的 Linux 主機上執行安裝程式。安裝完成後，在私密終端機執行 `easyshell token` 取得一次性設定權杖，再開啟 `http://localhost:18880/setup` 建立第一個帳號。系統沒有預設帳號。

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

### 使用 Docker Compose 手動部署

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
| **平台特性** | 多語系介面、深色/淺色主題、響應式設計、稽核日誌 |

---

## 系統架構

```
┌──────────────┐       HTTP/WS        ┌──────────────────┐
│  EasyShell   │◄─────────────────────►│   EasyShell      │
│    Agent     │  註冊 / 心跳跳動      │      伺服器      │
│  (Go 1.26)   │  腳本執行 / 日誌     │ (Spring Boot 4.2)│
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
| 伺服器 | Java 17, Spring Boot 4.2, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| Agent | Go 1.26, 單一二進位檔案, 零執行時依賴 |
| 網頁前端 | React 19, TypeScript, Vite 8, Ant Design 6 |
| 資料庫 | MySQL 8.4 |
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
