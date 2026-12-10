<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**オープンソースでセルフホストできる、サーバー運用向け AI ワークスペース。**

質問から始め、根拠に基づいて判断する。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**言語**: [English](./README.md) | [简体中文](./README.zh-CN.md) | [繁體中文](./README.zh-TW.md) | [한국어](./README.ko.md) | [Русский](./README.ru.md) | 日本語

---

## なぜ EasyShell なのか？

EasyShell は、複数の Linux サーバーを管理する運用・DevOps チーム向けのワークスペースです。AI チャットで調査を始め、ホストの状態、点検レポート、再利用できるスクリプトをもとに次の対応を決めます。タスク結果と承認履歴は後から確認でき、引き継ぎにも使えます。

<p align="center">
  <img src="docs/images/ai-chat.png" alt="ツール呼び出し、サブエージェント、タスク、承認、プロジェクトノートを使って db-prod-01 のディスク増加を調べる EasyShell の AI チャット" width="100%" />
</p>

---

## コア機能

### ナレッジベース

<p align="center">
  <img src="docs/images/knowledge-library-en.png" alt="共有ライブラリと障害対応手順のサンプルを表示する EasyShell のナレッジベース" width="92%" />
</p>

### 1. ホストセキュリティと調査の根拠

リスク台帳には、重要度、観測した事実、AI の評価、対応履歴が残ります。スクリプトの実行前確認はリスクと設定に応じて行われ、ワークフローには承認ステップを追加できます。詳しくは [SECURITY.md](./SECURITY.md) を参照してください。

<p align="center">
  <img src="docs/images/security.png" alt="ホストのリスク台帳と対応状況" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding.png" alt="リスクの詳細：対象ホスト、AI の評価、修正案" width="92%" />
</p>
<p align="center">
  <img src="docs/images/security-finding-evidence.png" alt="観測結果、検証結果、対応履歴" width="92%" />
</p>

### 2. ビジュアルワークフロー

キャンバス上でスクリプト、条件分岐、AI 分析、通知、人による承認を組み合わせます。公開したワークフローはバージョン管理され、ステップごとに実行結果を確認できます。[ワークフローガイド（英語）](https://docs.easyshell.ai/guides/workflow/)も参照してください。

<p align="center">
  <img src="docs/images/workflows.png" alt="承認とヘルスチェックによる分岐を含むリリースワークフローの編集画面" width="92%" />
</p>

### 3. 複数ホストのターミナルとファイル管理

ブラウザーで最大 10 台までのホストを並べて開けます。ホストごとにターミナルとファイルを表示でき、ファイルの一括選択、アップロード、ダウンロード、ホスト間転送に対応します。

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="複数ホストのターミナルを並べたワークスペース" width="92%" />
</p>
<p align="center">
  <img src="docs/images/file-workspace.png" alt="ホスト別のファイル一覧と一括選択" width="92%" />
</p>

### 4. ホスト一覧とクラスター

ホストの接続状況と CPU、メモリー、ディスクの推移を、表やカードで確認できます。クラスターや状態で絞り込め、CSV による一括登録やホストエージェントの導入・更新にも対応します。

<p align="center">
  <img src="docs/images/host-management.png" alt="絞り込みとリソースの推移を表示したホスト一覧" width="92%" />
</p>
<p align="center">
  <img src="docs/images/clusters.png" alt="クラスターごとのホスト数、接続状況、リソース概要" width="92%" />
</p>

**ルールエンジン。** OS、ハードウェア容量、ホストタグ、Shell の出力でクラスターのメンバーを自動分類できます。追加・削除を事前に確認し、更新履歴で実際の変更を確認できます。[使い方（英語）](https://docs.easyshell.ai/guides/rule-engine/)。

### 5. ダッシュボードと Game View

ホストの稼働状況、タスク、未対応のリスクを一覧で確認できます。Game View では注意が必要なホストをクラスターごとに把握できます。

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="ホスト、タスク、リスクが一覧できる運用ダッシュボード" width="92%" />
</p>
<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="ホストとクラスターの配置を表示する Game View" width="92%" />
</p>

### 6. AI スクリプトアシスタント

> やりたいことを説明するだけ。AI がスクリプトを作成。差分を確認して、ワンクリックで適用。

AI スクリプトワークベンチは、要件を自然言語で説明すると、AI が選択した OS 向けのシェルスクリプトを生成（または修正）する分割パネルエディタです。スクリプトが作成される様子をリアルタイムで確認できます。組み込みの差分ビューにより、変更箇所が正確に強調表示されます。サマリータブでは、修正内容が日本語で解説されます。

<p align="center">
  <img src="docs/images/script-library.png" alt="再利用できるスクリプトとテンプレートのライブラリー" width="92%" />
</p>

**動作の仕組み:**
1. **記述** — 自然言語で要件を記述し、ターゲット OS を選択
2. **生成** — AI が本番環境レベルのスクリプトをリアルタイムでストリーミング生成
3. **レビュー** — 組み込みの差分ビューがすべての変更を強調表示、サマリータブが修正内容を解説
4. **適用** — ワンクリックでスクリプトライブラリに保存、または即座に配布

### 7. AI タスクオーケストレーション

> 「すべてのホストのディスクとメモリを確認し、80% を超えているものがあればフラグを立てて、修正案を提示して。」 — これだけで完了です。

AI チャットインターフェースでは、高レベルの運用目標を指示できます。AI はそれらをマルチステップの実行プラン（調査 → 分析 → 報告）に分解し、ターゲットホストにスクリプトを配布して結果を収集します。そして、リスク評価と実行可能な推奨事項を含む構造化された分析結果を、一度のやり取りで提供します。

**動作の仕組み:**
1. **指示** — AI チャットで高レベルの目標を記述（例：「すべてのホストのディスクを確認」）
2. **計画** — AI が目標をマルチステップ実行プランに分解（調査 → 分析 → 報告）
3. **実行** — スクリプトがターゲットホストに並列配布され、結果が自動収集
4. **報告** — AI がリスク評価と実行可能な推奨事項を含む構造化された分析を提供

### 8. AI スケジュール点検

> **Cron → スクリプト → AI 分析 → インテリジェントアラート** — AI が出力を分析し、チームへの通知が必要かどうかを自律的に判断します。

cron 式で点検タスクをスケジュールし、組み込みスクリプトライブラリからスクリプトを選択できます。EasyShell はスケジュールに従ってエージェントにスクリプトを配布し、出力（ディスク、メモリ、サービス、ログ）を収集して AI モデルに送信しインテリジェントな分析を行い、**AI が結果の重要度を判断して**、対応が必要な場合にのみ通知をプッシュします。

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="AI スケジュール点検 — Cron ベースのタスクで AI が出力を分析しインテリジェントなアラートを判断" width="90%" />
</p>

**動作の仕組み:**
1. **設定** — cron 式 + スクリプト（ライブラリから選択またはカスタム）+ AI 分析プロンプト + 通知ルール
2. **実行** — EasyShell がスケジュールに従ってターゲットエージェントに配布
3. **分析** — 出力が AI モデル（OpenAI / Gemini / GitHub Copilot / カスタム）に送信されインテリジェント分析を実行
4. **通知** — AI が重大度を評価し、対応が必要な場合に Bot チャネル経由でアラートをプッシュ

**通知モード:** 常にプッシュ、失敗時にプッシュ、警告時にプッシュ、または **AI が自律判断** — AI モデルが出力を評価し、アラートの必要性を自律的に判断します。

**対応 Bot チャネル** ([設定ガイド](https://docs.easyshell.ai/configuration/bot-channels/)):

| Bot | ステータス |
|-----|--------|
| [Telegram](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |
| [Discord](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |
| [Slack](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |
| [DingTalk (钉钉)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |
| [Feishu (飞书)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |
| [WeCom (企业微信)](https://docs.easyshell.ai/configuration/bot-channels/) | ✅ 対応済み |

### 9. リアルタイムストリーミングログ

> すべてのターゲットホストでスクリプトの実行をライブで確認できます。

スクリプトを配布すると、EasyShell はすべてのエージェントからの出力をリアルタイムでストリーミングします。カラーコード付きログ、タイムスタンプ、ホストごとのフィルタリングで問題を即座に発見できます — バッチジョブの完了を待つ必要はありません。

<p align="center">
  <img src="docs/images/task-center.png" alt="タスクセンター：進捗、実行結果、承認待ち" width="92%" />
</p>

監査ログでは、タスクの実行や承認、リスク対応の担当者、対象、結果を確認できます。

<p align="center">
  <img src="docs/images/audit-log.png" alt="担当者、操作、対象、結果を表示する監査ログ" width="92%" />
</p>

---

## クイックスタート

### RainYun でワンクリックデプロイ

RainYun のクラウドアプリストアから、Docker を自分で設定せずに EasyShell をデプロイできます。下のボタンは紹介リンクです。

[![RainYun で EasyShell をデプロイ](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://app.rainyun.com/apps/rca/store/8220?ref=MTg5Mjcw)

### Docker Compose でセルフホスト

```bash
git clone https://github.com/easyshell-ai/easyshell.git
cd easyshell
cp .env.example .env      # 必要に応じて .env を編集
docker compose up -d
```

ローカルでのビルドは不要です。ビルド済みイメージが [Docker Hub](https://hub.docker.com/u/laolupaojiao) から自動的にプルされます。

新規デプロイでは `http://localhost:18880/setup` を開き、初期設定トークンと任意のユーザー名・パスワードで最初のアカウントを作成してからログインします。`init-secrets` はトークンを非公開 secrets ボリュームの `/secrets/setup_token`（権限 `0600`）に保存し、非公開 `server.env` から渡します。ログや通常のシステム設定には保存しません。必要なら保護した `.env` に `EASYSHELL_SETUP_TOKEN` を設定してください。録画・画面共有を停止した私的端末でのみ確認し、ログやチャットに転記しないでください。詳細は [English setup instructions](README.md#quick-start) を参照。更新時は既存アカウントを保持し、初期設定を再開したり既定アカウントを再作成したりしません。全アカウント無効時は運用者による復旧が必要です。

> **GHCR を使用する場合**は、`.env` で以下を設定してください。
> ```
> EASYSHELL_SERVER_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-server:latest
> EASYSHELL_WEB_IMAGE=ghcr.io/easyshell-ai/easyshell/easyshell-web:latest
> ```

> **開発者向け：ソースからビルドする場合：**
> ```bash
> docker compose -f docker-compose.build.yml up -d
> ```

---

## 全機能リスト

| カテゴリ | 機能 |
|----------|----------|
| **AI インテリジェンス** | AI スクリプトアシスタント（生成 / 修正 / 差分 / サマリー）、AI タスクオーケストレーション（マルチステッププラン、並列実行、分析）、AI スケジュール点検（Cron ベース、AI 出力分析、インテリジェントアラート判断、マルチチャネル Bot プッシュ）、AI チャット、点検レポート、操作承認 |
| **運用** | スクリプトライブラリ、一括実行、リアルタイムストリーミングログ、ファイルマネージャー付き Web SSH ターミナル、**ワークフローエンジン**（視覚的 DAG キャンバス、ノード間パラメータ受け渡し、失敗ポリシー、人の承認、実行監視） |
| **インフラ** | ホスト管理、リアルタイムモニタリング、クラスターグルーピング、エージェント自動デプロイ |
| **管理** | ユーザー管理、システム構成、AI モデル設定（OpenAI / Gemini / Copilot / カスタム）、リスク制御 |
| **プラットフォーム** | 多言語対応（EN / ZH）、ダーク/ライトテーマ、レスポンシブデザイン、監査ログ |

---

## アーキテクチャ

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

## 技術スタック

| コンポーネント | テクノロジー |
|-----------|-----------|
| サーバー | Java 17, Spring Boot 3.5, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| エージェント | Go 1.24, シングルバイナリ, ランタイム依存ゼロ |
| Web | React 19, TypeScript, Vite 7, Ant Design 6 |
| データベース | MySQL 8.0 |
| キャッシュ | Redis 7 |

## プロジェクト構造

```
easyshell/
├── easyshell-server/           # 中央管理サーバー (Java / Spring Boot)
├── easyshell-agent/            # エージェントクライアント (Go, シングルバイナリ)
├── easyshell-web/              # Web フロントエンド (React + Ant Design)
├── docker-compose.yml          # 本番デプロイ (ビルド済みイメージをプル)
├── docker-compose.build.yml    # 開発用 (ソースからローカルビルド)
├── Dockerfile.server           # Server + Agent マルチステージビルド
├── Dockerfile.web              # Web フロントエンド マルチステージビルド
├── .github/workflows/          # CI/CD: Docker イメージのビルドと公開
└── .env.example                # 環境設定テンプレート
```

## ドキュメント

**[docs.easyshell.ai](https://docs.easyshell.ai)** で以下の情報を確認できます。

- インストール＆デプロイガイド
- はじめに（ウォークスルー）
- 設定リファレンス
- 開発ガイド

## コミュニティ

[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

Discord コミュニティに参加して、サポート、ディスカッション、最新情報をご確認ください。
**[https://discord.gg/akQqRgNB6t](https://discord.gg/akQqRgNB6t)**

## スターの推移

<a href="https://www.star-history.com/?type=date&amp;repos=easyshell-ai%2Feasyshell">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date&amp;theme=dark" />
    <img src="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date" alt="EasyShell の GitHub スター数の推移" />
  </picture>
</a>

## ライセンス

このプロジェクトは [MIT ライセンス](./LICENSE) の下でライセンスされています。
