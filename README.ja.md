<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell Logo" width="200" />
</p>

# EasyShell

**オープンソースでセルフホストできる、サーバー運用向け AI ワークスペース。**

> `api-03` の `/var/log` の使用率が 92% まで上がったのはなぜ？ 根拠を示して、変更する前に確認を取ってください。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)
[![Docs](https://img.shields.io/badge/Docs-docs.easyshell.ai-green.svg)](https://docs.easyshell.ai)
[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

**言語**: [English](./README.md) | [简体中文](./README.zh-CN.md) | [繁體中文](./README.zh-TW.md) | [한국어](./README.ko.md) | [Русский](./README.ru.md) | 日本語

---

[クイックスタート](#クイックスタート) · [主な機能](#主な機能) · [技術ブログ（英語）](https://easyshell.ai/blog)

## AI チャットで原因を調べる

チャットで `api-03` を選びます。この例では、使用中の 92 GiB のうち、`gateway/access.log` だけで 60 GiB を占めています。最後にログがローテーションされたのは 6 日前です。`logrotate -d` の出力を見ると、`/etc/logrotate.d/gateway-old` に重複したルールが見つかります。

AI の提案は、重複したルールを無効にし、ログをローテーションしてから、書き込みが終わったファイルを圧縮するというものです。調査結果と照らし合わせて内容を確認できます。**Plan モードで手順を立てても、修復の実行を許可したことにはなりません。**

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-chat.webp" />
    <img src="docs/images/v208/light/ai-chat.webp" alt="AI チャットで api-03 のディスク使用量を調べる例" width="100%" />
  </picture><br />
  <sub>AI チャットでの調査例。すべての画面は英語表示で、説明用に作成した架空の英語データを使用しています。</sub>
</p>

## 2.0.8 の AI 運用：同じアラートが再び出たら

チャットで監視プランを作成し、ホストとしきい値を指定します。アラート時に AI を起動する設定にしておくと、その時点の監視データに基づいて AI が原因を調べ、修復案を提示します。対象ホストとスクリプトの内容を確認し、疑問点は承認前に質問できます。

- **今回のみ許可**：承認は今回の実行に限ります。スクリプトが正常終了しても、復旧したとは限りません。EasyShell は実行結果とは別にディスク使用率を再測定し、修復前後の値を記録します。効果を確認できた手順は次回の参考になりますが、実行には改めて許可が必要です。
- **常に許可**：継続的な許可の対象となる修復案で、再検証に合格した場合にのみ有効になります。同じ障害が再発したときに、ホストの識別情報、スクリプトのバージョン、監視条件がすべて許可内容と一致すれば、自動で修復できます。許可はいつでも取り消せます。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-ops.webp" />
    <img src="docs/images/v208/light/ai-ops.webp" alt="api-03 などのホストの運用記録" width="100%" />
  </picture><br />
  <sub>運用記録では、障害の状態と修復結果を別々に確認できます。</sub>
</p>

## チャットからホストに届くまで

**ツールを段階的に探す仕組み。** モデルは調査の進み具合に応じてツールを探し、読み込みます。ディスク使用量に続いてログのローテーションについて質問するときも、同じセッションで選択したツールを引き続き使えます。ツールの読み込みによって実行権限が付与されることはありません。

**Server と Agent の役割。** Server は実行モード、対象範囲、権限、承認状況を確認してからタスクを送ります。ホスト上の Go 製 Agent はメトリクスを収集し、受け取ったタスクを実行して出力を返します。交代時には、次の担当者が Server の実行記録で実際の変更を確認できます。

## 2.0.7 の性能測定：Linux コンテナ 100 台

4 サービスで合計 2 vCPU・メモリ 2 GiB を共有する EasyShell の管理環境に、Agent を 1 つずつ配置したコンテナ 100 台を接続しました。アイドル時の確認は 18 回とも全台がオンラインで、ホスト一覧の応答時間は P50 が 783 ミリ秒、P95 が 1456 ミリ秒でした。読み取り専用の `df -h` は **100/100 台**で成功し、タスク全体の所要時間は **25.917 秒**でした。障害の診断、修復、再検証にかかる時間は測定していません。

[測定方法、レポート、元データを見る（英語）](https://easyshell.ai/benchmarks/easyshell-2-0-7-rca-100)

---

## 主な機能

### ナレッジベース

入力欄の `+` メニューからファイルを添付したり、メッセージごとにナレッジベース、Skills、MCP 接続を選んだりできます。MCP で呼び出せるのは条件を満たす読み取り専用ツールに限られ、設定済みの承認ルールが適用されます。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/knowledge.webp" />
    <img src="docs/images/v208/light/knowledge.webp" alt="共有ナレッジベースの一覧" width="92%" />
  </picture>
</p>

### 1. ホストセキュリティと調査の根拠

リスク台帳には、重要度、観測した事実、AI の評価、対応履歴が残ります。スクリプトの実行前確認はリスクと設定に応じて行われ、ワークフローには承認ステップを追加できます。詳しくは [SECURITY.md](./SECURITY.md) を参照してください。

### 2. ビジュアルワークフロー

キャンバス上でスクリプト、条件分岐、AI 分析、通知、人による承認を組み合わせます。公開したワークフローはバージョン管理され、ステップごとに実行結果を確認できます。[ワークフローガイド（英語）](https://docs.easyshell.ai/guides/workflow/)も参照してください。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/workflows.webp" />
    <img src="docs/images/v208/light/workflows.webp" alt="ディスク容量を確認するワークフローの編集画面" width="92%" />
  </picture>
</p>

### 3. 複数ホストのターミナルとファイル管理

ブラウザーで最大 10 台までのホストを並べて開けます。ホストごとにターミナルとファイルを表示でき、ファイルの一括選択、アップロード、ダウンロード、ホスト間転送に対応します。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/terminal.webp" />
    <img src="docs/images/v208/light/terminal.webp" alt="ブラウザーで開いたホストのターミナル" width="92%" />
  </picture>
</p>
<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/files.webp" />
    <img src="docs/images/v208/light/files.webp" alt="ホスト別のファイル管理画面" width="92%" />
  </picture>
</p>

### 4. ホスト一覧とクラスター

ホストの接続状況と CPU、メモリー、ディスクの推移を、表やカードで確認できます。クラスターや状態で絞り込め、CSV による一括登録やホストエージェントの導入・更新にも対応します。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/hosts.webp" />
    <img src="docs/images/v208/light/hosts.webp" alt="管理対象のホストとリソース使用状況" width="92%" />
  </picture>
</p>

**ルールエンジン。** OS、ハードウェア容量、ホストタグ、Shell の出力でクラスターのメンバーを自動分類できます。追加・削除を事前に確認し、更新履歴で実際の変更を確認できます。[使い方（英語）](https://docs.easyshell.ai/guides/rule-engine/)。

### 5. 運用ダッシュボード

ホストの稼働状況、タスク、未対応のリスク、承認待ちの件数を一覧で確認できます。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/dashboard.webp" />
    <img src="docs/images/v208/light/dashboard.webp" alt="ホスト、タスク、リスクが一覧できる運用ダッシュボード" width="92%" />
  </picture>
</p>

**Game View** に切り替えると、注意が必要なホストをクラスターごとの配置図で確認できます。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/game-view.webp" />
    <img src="docs/images/v208/light/game-view.webp" alt="Game View で 10 台のホストをクラスター別に表示。CPU 使用率が高い worker-03 が強調されています。" width="92%" />
  </picture>
</p>

### 6. AI スクリプトアシスタント

要件を伝えて対象 OS を選ぶと、AI がシェルスクリプトの草案や修正案を作成します。左右に分かれたエディターで作成中の内容、差分、変更点の要約を確認し、ライブラリに保存できます。ホストに配布する際は権限の確認と必要な承認を経ます。

### 7. AI タスクオーケストレーション

> 選択したホストでディスクとメモリの使用率を調べ、80% を超える項目を挙げて対処法を提案してください。

AI が調査を複数の手順に分けます。スクリプトが必要な場合、EasyShell は許可された範囲で複数のホストに並行して配布できます。AI が結果をまとめ、リスクと対応案を報告します。

### 8. AI スケジュール点検

> **Cron → スクリプト → AI 分析 → インテリジェントアラート** — AI が出力を分析し、チームへの通知が必要かどうかを自律的に判断します。

cron 式で点検タスクをスケジュールし、組み込みスクリプトライブラリからスクリプトを選択できます。EasyShell はスケジュールに従ってエージェントにスクリプトを配布し、出力（ディスク、メモリ、サービス、ログ）を収集して AI モデルに送信しインテリジェントな分析を行い、**AI が結果の重要度を判断して**、対応が必要な場合にのみ通知をプッシュします。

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
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/tasks.webp" />
    <img src="docs/images/v208/light/tasks.webp" alt="タスクセンター：進捗、実行結果、承認待ち" width="92%" />
  </picture>
</p>

監査ログでは、タスクの実行や承認、リスク対応の担当者、対象、結果を確認できます。

---

## クイックスタート

### RainYun で EasyShell をプリインストール

RainYun でサーバーを注文する際に、プリインストールするソフトウェアとして EasyShell を選択できます。推奨する最小構成は **2 vCPU・メモリ 2 GB（2C2G）** です。下のボタンは紹介リンクです。

[![RainYun で EasyShell をデプロイ](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://www.rainyun.com/MTg5Mjcw_)

### Linux にインストールする

新しい Linux ホストで次のコマンドを実行します。

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

インストール後、他の人から見えない端末で `easyshell token` を実行して初期設定用のワンタイムトークンを取得し、`http://localhost:18880/setup` で最初のアカウントを作成します。既定のアカウントはありません。

### Docker Compose で手動デプロイする

```bash
git clone https://github.com/easyshell-ai/easyshell.git
cd easyshell
cp .env.example .env      # 必要に応じて .env を編集
docker compose up -d
```

ローカルでのビルドは不要です。ビルド済みイメージが [Docker Hub](https://hub.docker.com/u/laolupaojiao) から自動的にプルされます。

新規デプロイでは `http://localhost:18880/setup` を開き、初期設定トークンと任意のユーザー名・パスワードで最初のアカウントを作成してからログインします。`init-secrets` はトークンを非公開 secrets ボリュームの `/secrets/setup_token`（権限 `0600`）に保存し、非公開 `server.env` から渡します。ログや通常のシステム設定には保存しません。必要なら保護した `.env` に `EASYSHELL_SETUP_TOKEN` を設定してください。録画・画面共有を停止した端末でのみ確認し、ログやチャットに転記しないでください。詳細は[初期設定の手順（英語）](README.md#quick-start)を参照してください。更新時は既存アカウントを保持し、初期設定を再開したり既定アカウントを再作成したりしません。全アカウント無効時は運用者による復旧が必要です。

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
| **プラットフォーム** | 多言語対応、ダーク/ライトテーマ、レスポンシブデザイン、監査ログ |

---

## アーキテクチャ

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

## 技術スタック

| コンポーネント | テクノロジー |
|-----------|-----------|
| サーバー | Java 17, Spring Boot 4.2, Gradle, JPA/Hibernate, Spring AI, Spring Security |
| エージェント | Go 1.26, シングルバイナリ, ランタイム依存ゼロ |
| Web | React 19, TypeScript, Vite 8, Ant Design 6 |
| データベース | MySQL 8.4 |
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
