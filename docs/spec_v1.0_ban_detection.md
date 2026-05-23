# 仕様書 v1.0 — BAN検知精度改善 & 自動アカウント昇格システム

**作成日:** 2026-03-28
**担当:** SPECTER (GHOST Team 要件定義)
**対象システム:** AutoTweetWork (Java 21 / Selenium / Telegram Bot / SQLite)
**ステータス:** 設計工程への引き渡し待ち

---

## 1. 背景・課題

### 1.1 現状の問題

| 問題 | 詳細 |
|------|------|
| 誤検知率が高い | BANあり・なし両方でスコア〜40%前後に集中し、判別不能 |
| 閾値が機能していない | BANNED閾値0.70に対してスコアが中間域に偏る |
| 手動切り替えのみ | BAN確定後も自動で次アカウントに移れない |
| 検知アカウントが兼用 | メインアカウント自身で自己診断するためシャドウBAN下では正確に検索できない |

### 1.2 根本原因

- `SearchChecker` がメインセッション（BAN対象）で検索しているため、BAN状態で検索しても正しい結果が返らない
- シグナルの重みが固定値で、誤検知が多いシグナルと精度の高いシグナルが同等に扱われている
- 3回連続判定があっても、各スコアが40%前後に集中するため閾値0.70に達しない

---

## 2. 解決方針

### 2.1 アーキテクチャ変更：3アカウント構成

| アカウント | 役割 | 特徴 |
|-----------|------|------|
| **メインA** | 投稿専用 | ローテーション対象。BANされたら昇格で交代 |
| **サブB** | 待機プール | 次のメインA候補。複数ストック可能 |
| **チェッカーC** | BAN確認専用 | 永続保持・投稿しない・検索のみ実行 |

**ポイント:** チェッカーCは投稿しないため、自身がシャドウBANされるリスクがほぼゼロ。チェッカーCの視点から見たメインAの露出状況が真の検知結果となる。

### 2.2 新検知シグナル：ハッシュタグクロス検証

- メインAがツイートした際に使用したハッシュタグを記録
- チェッカーCが同ハッシュタグで検索し、メインAのツイートが検索結果に含まれるか確認
- 含まれる → NORMAL / 含まれない → BAN確定

---

## 3. 機能要件

### 3.1 BAN検知フロー（新方式）

```
1. メインAがツイート投稿
2. 投稿時のハッシュタグ・ツイートIDを記録（DBまたはメモリ）
3. チェッカーCセッションで即座にハッシュタグ検索を実行
4. 検索結果にメインAのツイートが含まれるか判定
   - 含まれる → BAN解除 or NORMAL継続
   - 含まれない → BAN確定
5. BAN確定時：Telegramに即時通知
6. サブBをメインAに自動昇格
7. 新しいサブBの追加を促すアナウンスをTelegramで送信（ID/PW入力待ち）
8. 永続ループ継続
```

### 3.2 アカウント昇格フロー

```
BAN確定
 ↓
accounts テーブル内のサブB（role='sub'）を取得
 ↓
先頭のサブBをrole='main'に更新
 ↓
旧メインAをrole='banned'に更新（履歴として保持）
 ↓
チェッカーCはrole='checker'として変更なし
 ↓
Telegramに昇格完了通知
 ↓
「新しいサブアカウントを追加してください」通知
 ↓
ユーザーがTelegramでID/PWを送信 → 新サブとして登録
```

### 3.3 Telegram通知要件

| イベント | 通知内容 |
|---------|---------|
| BAN確定 | メインAのusername、検知時刻、BANと判定した根拠（ハッシュタグ検索ヒットなし） |
| 昇格完了 | 新メインのusername、旧メインのusername |
| サブB不足 | 「サブアカウントが不足しています。ID/PWを送信してください」 |
| サブB追加完了 | 追加されたusername、現在のサブ数 |

### 3.4 Telegramコマンド追加（必要に応じて）

| コマンド | 機能 |
|---------|------|
| `/addaccount` | サブBアカウントのID/PW受付（既存 `/addcookie` の拡張または新設） |
| `/status` | 現在のメインA・サブB数・チェッカーCのステータス表示 |
| `/accounts` | 全アカウント一覧表示（role・username・BAN状態） |

---

## 4. 非機能要件

### 4.1 検知速度

- ツイート投稿後 **30秒以内** にチェッカーCが検索実行完了
- BAN確定からTelegram通知まで **5秒以内**

### 4.2 信頼性

- チェッカーCのcookieが失効した場合、Telegramに警告通知（検知不能状態の明示）
- サブBが0件の状態でBANが発生した場合、投稿停止＋Telegramに緊急通知

### 4.3 データ永続化

- アカウント情報はSQLite（既存の `account_cookies` テーブルを拡張）
- ツイート投稿履歴（ハッシュタグ・ツイートID）を `tweet_history` テーブルに記録

---

## 5. DBスキーマ変更

### 5.1 `account_cookies` テーブル拡張

現行:
```sql
CREATE TABLE account_cookies (
    id INTEGER PRIMARY KEY,
    username TEXT,
    cookies TEXT,
    is_active INTEGER DEFAULT 1
);
```

変更後:
```sql
ALTER TABLE account_cookies ADD COLUMN role TEXT DEFAULT 'sub';
-- role: 'main' | 'sub' | 'checker' | 'banned'
ALTER TABLE account_cookies ADD COLUMN priority INTEGER DEFAULT 0;
-- priority: サブBの昇格順序（数値が小さいほど先に昇格）
ALTER TABLE account_cookies ADD COLUMN added_at DATETIME DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE account_cookies ADD COLUMN banned_at DATETIME;
```

### 5.2 新規テーブル：`tweet_history`

```sql
CREATE TABLE IF NOT EXISTS tweet_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id INTEGER,
    tweet_id TEXT,
    hashtags TEXT,          -- カンマ区切り
    posted_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    check_result TEXT,      -- 'NORMAL' | 'BANNED' | 'PENDING'
    checked_at DATETIME
);
```

---

## 6. 実装スコープ（優先度付き）

| # | 機能 | 優先度 | 工数感 |
|---|------|--------|--------|
| 1 | チェッカーCアカウントの分離（role='checker'でセッション管理） | 必須 | S |
| 2 | ハッシュタグクロス検証シグナル（新シグナルS6） | 必須 | M |
| 3 | BAN確定時の自動昇格ロジック | 必須 | M |
| 4 | Telegram昇格完了通知 | 必須 | S |
| 5 | サブB不足時の緊急通知＆入力待ち | 必須 | S |
| 6 | `/addaccount` コマンド（ID/PW → cookie取得） | 必須 | M |
| 7 | DBスキーマ拡張（role・tweet_history） | 必須 | S |
| 8 | `/status` `/accounts` コマンド | 推奨 | S |
| 9 | 旧5シグナル方式の廃止または重み再調整 | 推奨 | S |
| 10 | チェッカーC cookie失効アラート | 推奨 | S |

---

## 7. 廃止・変更対象

| 対象 | 対応 |
|------|------|
| 旧 `ShadowBanDetector`（5シグナル） | 新検知ロジックで置き換え or 補助シグナルとして残す |
| 旧 `is_active` フラグ | `role` カラムで代替 |
| `/switch` コマンド（手動切替） | 自動昇格で代替（コマンド自体は残してもよい） |

---

## 8. 未確定事項（設計工程での確認が必要）

| # | 質問 | 影響範囲 |
|---|------|---------|
| Q1 | チェッカーCのcookie取得方法は？（既存の `/addcookie` フローと同じか） | 初期セットアップ手順 |
| Q2 | ハッシュタグなしのツイートはどう扱うか？（ツイートID直接アクセスでの存在確認に切り替えるか） | 検知シグナルのフォールバック設計 |
| Q3 | サブBの上限数は？（無制限 or 最大N件） | プール管理ロジック |
| Q4 | BANと判定した旧メインAのアカウントを将来的に再利用するか？（role='banned' → 'sub' に復帰する機能が必要か） | アカウントライフサイクル |
| Q5 | Telegramでのサブ追加時、cookieを手動で貼り付けるか、ID/PW入力でSeleniumがログイン＆取得するか | `/addaccount` 実装方針 |

---

## 9. 制約事項

- 実行環境：Linux VPS（headless Chrome / Selenium）
- 言語：Java 21
- FrameWork：既存のTelegram Bot基盤（TelegramLongPollingBot）を継続使用
- Twitter API不使用（Seleniumによるブラウザ操作のみ）
- 複数セッションの同時実行が必要（メインAとチェッカーCが別セッション）

---

*このドキュメントは設計工程への引き渡し用仕様書です。未確定事項（第8章）は設計フェーズ開始前に確認・決定してください。*
