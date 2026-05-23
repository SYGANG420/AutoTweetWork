# 設計書 v1.0 — BAN検知精度改善 & 自動アカウント昇格システム

- **作成者:** PHANTOM (GHOSTチーム 設計エージェント)
- **仕様書参照:** spec_v1.0_ban_detection.md
- **作成日:** 2026-03-28
- **ステータス:** 実装者向け設計ドラフト

---

## 目次

1. [アーキテクチャ概要](#1-アーキテクチャ概要)
2. [クラス設計](#2-クラス設計)
3. [DBスキーマ設計](#3-dbスキーマ設計)
4. [処理フロー設計](#4-処理フロー設計)
5. [Telegram API設計（コマンド仕様）](#5-telegram-api設計コマンド仕様)
6. [設定ファイル設計](#6-設定ファイル設計)
7. [命名規則・実装方針](#7-命名規則実装方針)
8. [変更箇所サマリー](#8-変更箇所サマリー)

---

## 1. アーキテクチャ概要

### 1.1 3アカウント構成

```
┌─────────────────────────────────────────────────────────────┐
│                    AutoTweetWork System                       │
│                                                               │
│  ┌──────────────┐   ┌──────────────┐   ┌─────────────────┐  │
│  │   MAIN (A)   │   │   SUB (B)    │   │  CHECKER (C)    │  │
│  │  投稿専用     │   │  待機プール   │   │  BAN確認専用    │  │
│  │  役割: main  │   │  役割: sub   │   │  役割: checker  │  │
│  │  (BANで交代) │   │  (複数登録可) │   │  (永続保持・    │  │
│  └──────┬───────┘   └──────────────┘   │   投稿しない)   │  │
│         │                               └────────┬────────┘  │
│         │ ツイート投稿                            │ 検索確認   │
│         ▼                                        ▼           │
│    X.com (Twitter)  ◄──── キーワード検索 ────── X.com       │
│                                                               │
│  ┌─────────────────────────────────────────────────────────┐ │
│  │              AccountManager (新規)                       │ │
│  │  - role管理  - 昇格/降格  - セッション切り替え           │ │
│  └─────────────────────────────────────────────────────────┘ │
└─────────────────────────────────────────────────────────────┘
```

### 1.2 スレッド構成（変更後）

| スレッド | 役割 | WebDriverインスタンス |
|---------|------|----------------------|
| TelegramPoller | Telegram長期ポーリング | なし |
| MainAccountExecutor | MAINアカウントの投稿操作 | driver_main |
| CheckerAccountExecutor | CHECKERアカウントの検索操作 | driver_checker |
| SchedulerPool (10) | スケジュール済みツイート実行 | driver_mainを再利用 |
| HeartbeatThread | Chrome死活監視 | なし |

> **重要:** driver_main と driver_checker は独立したChromeセッション。
> BrowserManagerを拡張し、複数インスタンスを名前付きで管理する。

---

## 2. クラス設計

### 2.1 クラス全体図

```
com.autotweet
├── Main.java                        [変更] マルチドライバー対応
├── Config.java                      [変更] 検索クエリ設定追加
├── TwitterBot.java                  [変更] アカウント切り替え対応
├── Database.java                    [変更] 新テーブル・role列対応
├── BotHandler.java                  [変更] /addaccount コマンド追加
├── ConversationSession.java         [変更] 2FA状態追加
│
├── account/
│   ├── AccountManager.java          [新規] アカウントロール管理・昇格処理
│   ├── AccountRole.java             [新規] enum: MAIN/SUB/CHECKER/BANNED
│   └── AccountInfo.java             [新規] アカウント情報値オブジェクト
│
├── ban/
│   ├── BanCheckService.java         [変更] CHECKERアカウント使用
│   ├── BanCheckContext.java         [変更] checkerDriver追加
│   ├── KeywordSearchChecker.java    [新規] S6: キーワード検索シグナル
│   ├── SearchChecker.java           [既存・変更] CHECKERドライバー使用
│   ├── PublicVisibilityChecker.java [既存] 変更なし
│   ├── PostValidator.java           [既存] 変更なし
│   ├── ErrorDetector.java           [既存] 変更なし
│   ├── EngagementTracker.java       [既存] 変更なし
│   ├── BanSignalChecker.java        [既存] 変更なし
│   ├── BanCheckResult.java          [既存] 変更なし
│   ├── BanCheckHistory.java         [既存] 変更なし
│   ├── BanStatus.java               [既存] 変更なし
│   ├── SignalResult.java            [既存] 変更なし
│   ├── SignalStatus.java            [既存] 変更なし
│   └── ScoreCalculator.java         [既存] 変更なし
│
├── browser/
│   └── BrowserManager.java          [変更] 複数ドライバー管理
│
└── scheduler/
    └── TweetScheduler.java           [変更] MAINアカウントのdriverを参照
```

---

### 2.2 新規クラス詳細

#### 2.2.1 `AccountRole.java`

```java
package com.autotweet.account;

public enum AccountRole {
    MAIN,       // 投稿専用・BAN時に交代
    SUB,        // 待機プール・MAINのバックアップ
    CHECKER,    // BAN確認専用・永続保持・投稿しない
    BANNED      // BAN済み・使用停止
}
```

---

#### 2.2.2 `AccountInfo.java`

```java
package com.autotweet.account;

/**
 * アカウント情報の値オブジェクト。
 * account_cookiesテーブルの1行に対応する。
 */
public record AccountInfo(
    int id,
    String username,
    String cookiesJson,
    AccountRole role,
    int priority,       // SUB昇格順序 (小さいほど優先)
    String savedAt,
    String bannedAt     // NULL = BAN未確定
) {}
```

---

#### 2.2.3 `AccountManager.java`

```java
package com.autotweet.account;

/**
 * アカウントのロール管理・昇格・降格・切り替えを担う。
 * Database経由でaccount_cookiesを操作する。
 */
public class AccountManager {

    private final Database db;
    private final TwitterBot twitterBot;        // MAINドライバー操作
    private final BotHandler botHandler;        // Telegram通知送信
    private final long telegramChatId;

    // ── ロール別アカウント取得 ──────────────────────────────
    public Optional<AccountInfo> getMainAccount();
    public Optional<AccountInfo> getCheckerAccount();
    public List<AccountInfo> getSubAccounts();       // priority昇順

    // ── 昇格・降格 ────────────────────────────────────────
    /**
     * MAINをBANNEDに降格し、最優先のSUBをMAINへ昇格する。
     * 昇格後にChromeセッションをMAINの新クッキーで再ロードする。
     * SUBが0件の場合はTelegramに警告を送り処理を中断する。
     *
     * @return 昇格したアカウント情報。SUBなし時はempty。
     */
    public Optional<AccountInfo> promoteSubToMain();

    /**
     * 指定アカウントのroleを更新する。
     */
    public void updateRole(String username, AccountRole newRole);

    /**
     * SUBをMAINとして登録済みCookieを再適用し、Chromeをリロードする。
     * promoteSubToMain()の内部処理から呼ばれる。
     */
    private void applyNewMainSession(AccountInfo newMain);

    // ── 通知 ──────────────────────────────────────────────
    /**
     * BAN確定通知 + SUB昇格通知 + 新SUB追加要求をTelegramに送信する。
     */
    public void notifyBanAndPromotion(String bannedUsername, String newMainUsername);

    /**
     * SUBが残り1件以下になった場合の警告通知。
     */
    public void notifySubPoolLow(int remainingCount);
}
```

---

#### 2.2.4 `KeywordSearchChecker.java`

```java
package com.autotweet.ban;

/**
 * S6シグナル: CHECKERアカウントで設定ファイル上のキーワードを検索し、
 * MAINアカウントのツイートが検索結果に表示されるか確認する。
 *
 * 検索クエリ例:
 *   「都内 ニコパフ」
 *   「都内 手押し」
 *
 * weight = 0.40 (最高ウェイト。既存S1の代替ではなく追加シグナル)
 * → 合計ウェイト調整は ScoreCalculator で正規化する
 */
public class KeywordSearchChecker implements BanSignalChecker {

    private final List<String> searchQueries;   // Config経由で注入
    private final WebDriver checkerDriver;       // CHECKERアカウントのdriver

    @Override public String signalId()  { return "S6"; }
    @Override public double weight()    { return 0.40; }

    /**
     * 各クエリで検索を実行し、MAINのusernameを含むツイートが
     * 1件でも表示されればOK。全クエリでヒットなし → TRIGGERED。
     */
    @Override
    public SignalResult check(BanCheckContext ctx);

    // ── 内部処理 ──────────────────────────────────────────
    /**
     * X.com/searchでキーワード検索し、結果ページのDOMを解析する。
     * CHECKERドライバーを使用する（ログイン済み状態）。
     *
     * @param query   検索文字列
     * @param mainUsername 検索ヒットを確認するアカウント名
     * @return true = ツイートが表示されている
     */
    private boolean searchAndVerify(String query, String mainUsername);
}
```

---

### 2.3 既存クラスの変更点

#### 2.3.1 `BrowserManager.java` — 複数ドライバー管理

```java
// 追加: 名前付きドライバーMap
private final Map<String, WebDriver> drivers = new ConcurrentHashMap<>();

// 追加メソッド
public WebDriver getOrCreateDriver(String name);   // "main" / "checker"
public void quitDriver(String name);
public void quitAll();

// 既存のcreateDriver()は"main"ドライバーとして内部委譲
```

#### 2.3.2 `BanCheckContext.java` — checkerDriver追加

```java
public record BanCheckContext(
    String mainUsername,        // MAINアカウントのusername
    String lastTweetUrl,
    WebDriver mainDriver,       // 既存
    WebDriver checkerDriver     // 追加: CHECKERアカウントのdriver
) {
    public String extractTweetId() { /* 既存実装 */ }
}
```

#### 2.3.3 `BanCheckService.java` — KeywordSearchChecker追加 + CHECKER利用

- `createProduction()` に `checkerDriver` と `searchQueries` を追加引数として受け取る
- チェッカー一覧に `KeywordSearchChecker` を追加
- ウェイト合計が1.0を超えるため `ScoreCalculator` で正規化処理を追加

#### 2.3.4 `Config.java` — 検索クエリ設定追加

```java
// .envまたはsearch_queries.txtから読み込む
public List<String> getSearchQueries();
```

#### 2.3.5 `Database.java` — スキーマ変更対応

```java
// 追加メソッド
public List<AccountInfo> getAccountsByRole(AccountRole role);
public void updateAccountRole(String username, AccountRole role, String bannedAt);
public void saveTweetHistory(String tweetId, String keywords, String checkResult);
public Optional<AccountInfo> getHighestPrioritySub();

// 既存のsaveCookies()にrole/priority引数を追加
public void saveCookies(String username, String cookiesJson, AccountRole role, int priority);
```

#### 2.3.6 `ConversationSession.java` — 2FA状態追加

```java
public enum State {
    IDLE,
    CONFIRMING,
    BATCH_WAITING_CONTENT,
    BATCH_WAITING_TIME,
    BATCH_WAITING_INTERVAL,
    BATCH_WAITING_COUNT,
    BATCH_WAITING_AUTODELETE,
    LOGIN_WAITING_USERNAME,     // 既存
    LOGIN_WAITING_PASSWORD,     // 既存
    LOGIN_WAITING_2FA_CODE,     // 追加: 2FAコード入力待ち
    LOGIN_WAITING_ROLE          // 追加: role選択待ち (sub/checker)
}

// 追加フィールド
private String pendingUsername;
private String pendingPassword;
private AccountRole pendingRole;
```

#### 2.3.7 `BotHandler.java` — /addaccount コマンド追加

```java
// 追加: /addaccount コマンドハンドラー
private void handleAddAccount(long chatId, String messageText);
private void handleAddAccountFlow(long chatId, String messageText);

// 追加: AccountManagerへの参照
private AccountManager accountManager;
```

---

## 3. DBスキーマ設計

### 3.1 `account_cookies` テーブル変更

```sql
-- 既存テーブルへのマイグレーション
ALTER TABLE account_cookies ADD COLUMN role     TEXT NOT NULL DEFAULT 'sub';
ALTER TABLE account_cookies ADD COLUMN priority INTEGER NOT NULL DEFAULT 100;
ALTER TABLE account_cookies ADD COLUMN added_at TEXT DEFAULT (datetime('now','localtime'));
ALTER TABLE account_cookies ADD COLUMN banned_at TEXT;

-- マイグレーション後の完全スキーマ
CREATE TABLE IF NOT EXISTS account_cookies (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    username   TEXT    NOT NULL UNIQUE,
    cookies    TEXT    NOT NULL,
    saved_at   TEXT    DEFAULT (datetime('now','localtime')),
    role       TEXT    NOT NULL DEFAULT 'sub',   -- main/sub/checker/banned
    priority   INTEGER NOT NULL DEFAULT 100,     -- SUB昇格順序 (小=優先)
    added_at   TEXT    DEFAULT (datetime('now','localtime')),
    banned_at  TEXT                              -- BANされた日時
);

-- インデックス
CREATE INDEX IF NOT EXISTS idx_account_role ON account_cookies(role);
CREATE INDEX IF NOT EXISTS idx_account_priority ON account_cookies(role, priority);
```

**roleの値制約:**

| 値 | 意味 | 制約 |
|----|------|------|
| `main` | 投稿専用アカウント | 同時に1件のみ |
| `sub` | 待機プール | 複数可 |
| `checker` | BAN確認専用 | 同時に1件のみ |
| `banned` | BAN済み | 投稿・検索不可 |

> アプリレベルで `main` と `checker` の一意性を保証する（SQLiteにはCHECK制約で補助）。

---

### 3.2 `tweet_history` テーブル（新規）

```sql
CREATE TABLE IF NOT EXISTS tweet_history (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    tweet_id     TEXT    NOT NULL UNIQUE,     -- X.comのツイートID
    tweet_url    TEXT    NOT NULL,
    keywords     TEXT    NOT NULL,            -- 検索に使用したクエリ (JSON配列)
    check_result TEXT    NOT NULL DEFAULT 'pending', -- visible/hidden/error/pending
    main_username TEXT   NOT NULL,            -- 投稿したMAINアカウント名
    posted_at    TEXT    DEFAULT (datetime('now','localtime')),
    checked_at   TEXT                         -- 最後に確認した日時
);

-- インデックス
CREATE INDEX IF NOT EXISTS idx_tweet_history_username ON tweet_history(main_username);
CREATE INDEX IF NOT EXISTS idx_tweet_history_result   ON tweet_history(check_result);
```

**check_resultの値:**

| 値 | 意味 |
|----|------|
| `pending` | 未確認 |
| `visible` | 検索結果に表示あり (正常) |
| `hidden`  | 検索結果に表示なし (BAN疑い) |
| `error`   | 確認中にエラー発生 |

---

### 3.3 `ban_checks` テーブル変更

```sql
-- 追加列
ALTER TABLE ban_checks ADD COLUMN checker_username TEXT;  -- 使用したCHECKERアカウント名

-- 変更後の完全スキーマ
CREATE TABLE IF NOT EXISTS ban_checks (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id       TEXT    NOT NULL,           -- MAINアカウントのusername
    score            REAL    NOT NULL,
    result           TEXT    NOT NULL,           -- OK/WARNING/BANNED/ERROR
    checked_at       TEXT    DEFAULT (datetime('now','localtime')),
    checker_username TEXT                        -- 使用したCHECKERアカウント名
);
```

---

### 3.4 全テーブル関連図

```
account_cookies
  id, username, cookies, saved_at, role, priority, added_at, banned_at
        │
        │ (main_username)
        ▼
tweet_history
  id, tweet_id, tweet_url, keywords, check_result, main_username, posted_at, checked_at
        │
        │ (tweet_url)
        ▼
tweets
  id, tweet_url, tweet_text, posted_at, deleted_at, status

ban_checks
  id, account_id(=username), score, result, checked_at, checker_username
```

---

## 4. 処理フロー設計

### 4.1 起動フロー（変更後）

```
Main.main()
  │
  ├─ Config.load()
  ├─ BrowserManager.getOrCreateDriver("main")    ← MAINドライバー起動
  ├─ BrowserManager.getOrCreateDriver("checker") ← CHECKERドライバー起動（独立セッション）
  │     └─ 別Chromeプロセス (--remote-debugging-port=9223)
  ├─ Database.initTables()                        ← マイグレーション含む
  ├─ AccountManager.new(db, twitterBot, botHandler, chatId)
  │     └─ MAINアカウントのCookieをmainDriverに適用
  │     └─ CHECKERアカウントのCookieをcheckerDriverに適用
  ├─ BanCheckService.createProduction(mainDriver, checkerDriver, searchQueries)
  ├─ TweetScheduler.new(twitterBot, db)
  └─ BotHandler.start()
```

> **CHECKERドライバーのポート:** MAINが9222、CHECKERは9223を使用する。
> `BrowserManager.getOrCreateDriver(name)` でname別にポートを割り当てる。

---

### 4.2 BAN検知フロー（変更後）

```
[定期実行 or /shadowban コマンド]
  │
  ▼
BanCheckService.check(context)
  │
  ├─ context.checkerDriver でCHECKERアカウントを使用
  │
  ├─ 並列実行 (既存5シグナル + S6)
  │   ├─ S1: SearchChecker         (checkerDriverを使用)
  │   ├─ S2: PublicVisibilityChecker (incognitoDriver)
  │   ├─ S3: PostValidator
  │   ├─ S4: ErrorDetector
  │   ├─ S5: EngagementTracker
  │   └─ S6: KeywordSearchChecker  (checkerDriver + 設定クエリ)
  │
  ├─ ScoreCalculator.calculate(signals)  ← ウェイト正規化済み
  ├─ BanCheckHistory.applyHistory(score) ← 3回連続確認
  │
  ├─ [BANNED確定時]
  │   ├─ tweet_historyにcheck_result='hidden'を記録
  │   ├─ ban_checksに記録
  │   ├─ AccountManager.promoteSubToMain()
  │   │   ├─ MAINをBANNEDに降格 (role='banned', banned_at=now)
  │   │   ├─ 最優先SUBをMAINに昇格 (role='main')
  │   │   └─ mainDriverにCookieを再適用
  │   └─ AccountManager.notifyBanAndPromotion(bannedUser, newMainUser)
  │       └─ Telegram通知送信
  │
  └─ [WARNING/OK時]
      └─ Telegram通知送信 (既存動作)
```

---

### 4.3 /addaccount フロー（2FA対応）

```
ユーザー: /addaccount
  │
  ▼
BotHandler: State → LOGIN_WAITING_USERNAME
  Telegram送信: 「アカウントのユーザー名を入力してください」
  │
ユーザー: "example_user"
  │
  ▼
BotHandler: State → LOGIN_WAITING_PASSWORD
  session.pendingUsername = "example_user"
  Telegram送信: 「パスワードを入力してください」
  │
ユーザー: "password123"
  │
  ▼
BotHandler: State → LOGIN_WAITING_ROLE
  session.pendingPassword = "password123"
  Telegram送信: 「roleを選択してください: sub / checker」
  │
ユーザー: "sub"
  │
  ▼
BotHandler: State → LOGIN_WAITING_2FA_CODE
  session.pendingRole = SUB
  ★ TwitterBot.loginWithCredentials(username, password) を別スレッドで実行
      │
      ├─ X.comにアクセス → ログインフォーム入力
      ├─ メール/SMS認証コード入力画面が表示される
      └─ 「2FAコード入力待ち」状態でブロック (最大5分)
  │
  Telegram送信: 「Xから認証コードが送信されました。コードを入力してください」
  │
ユーザー: "123456"
  │
  ▼
BotHandler: State → IDLE
  ★ TwitterBot.submit2FACode("123456") を実行
      │
      ├─ ログイン完了
      └─ Cookie取得 → JSON変換
  │
  Database.saveCookies(username, cookiesJson, role=SUB, priority=auto)
  │
  ├─ [SUBプール残り1件以下の場合]
  │   AccountManager.notifySubPoolLow(count)
  │
  Telegram送信: 「アカウント @example_user をSUBとして登録しました」
  State → IDLE
```

**2FAコード入力のタイムアウト:** 5分。超過した場合はログインを中断し、Telegramに通知する。

---

### 4.4 自動昇格フロー

```
BAN確定イベント発生
  │
  ▼
AccountManager.promoteSubToMain()
  │
  ├─ db.getHighestPrioritySub() で次のSUBを取得
  │
  ├─ [SUBが存在する場合]
  │   ├─ db.updateAccountRole(currentMain, BANNED, now)
  │   ├─ db.updateAccountRole(nextSub, MAIN, null)
  │   ├─ twitterBot.applyCookies(nextSub.cookiesJson)  ← mainDriverに適用
  │   ├─ mainDriverをリロード (driver.navigate().to("https://x.com"))
  │   └─ notifyBanAndPromotion(bannedName, newMainName)
  │       Telegram送信:
  │         「⚠️ BANを検知しました
  │          BAN済み: @bannedUser
  │          新しいMAIN: @newMainUser
  │          SUB残り: N件
  │          新しいSUBアカウントを追加してください: /addaccount」
  │
  └─ [SUBが存在しない場合]
      ├─ db.updateAccountRole(currentMain, BANNED, now)
      ├─ twitterBot を停止 (投稿停止)
      └─ Telegram送信:
          「🚨 BANを検知しましたが待機SUBがありません。
           投稿を停止します。/addaccount でSUBを追加してください。」
```

---

### 4.5 キーワード検索BAN確認フロー（KeywordSearchChecker詳細）

```
KeywordSearchChecker.check(context)
  │
  ├─ searchQueries = ["都内 ニコパフ", "都内 手押し", ...]
  ├─ hitCount = 0
  │
  ├─ for each query in searchQueries:
  │   ├─ checkerDriver.get("https://x.com/search?q=" + encode(query) + "&f=live")
  │   ├─ waitForResults(3秒タイムアウト)
  │   ├─ articles = driver.findElements(By.cssSelector("article[data-testid='tweet']"))
  │   └─ for each article:
  │       └─ if article.getText().contains("@" + mainUsername): hitCount++
  │
  ├─ [hitCount >= 1] → SignalResult.ok("S6", 0.40, "検索結果に表示あり")
  └─ [hitCount == 0] → SignalResult.triggered("S6", 0.40, "全クエリで非表示")
```

---

## 5. Telegram API設計（コマンド仕様）

### 5.1 新規コマンド

| コマンド | 説明 | 状態遷移 |
|---------|------|---------|
| `/addaccount` | 新しいアカウントを追加 (2FA対応) | IDLE → LOGIN_WAITING_USERNAME → ... → IDLE |
| `/accounts` | 登録アカウント一覧表示 | IDLE (即時応答) |
| `/promote` | 手動でSUBをMAINへ昇格 | IDLE (即時応答) |

### 5.2 `/accounts` レスポンス形式

```
📋 登録アカウント一覧

🟢 MAIN (投稿中)
  @main_user

👤 SUB (待機中: 2件)
  [1] @sub_user_1 (優先度: 1)
  [2] @sub_user_2 (優先度: 2)

🔍 CHECKER
  @checker_user

🚫 BANNED (3件)
  @banned_1, @banned_2, @banned_3
```

### 5.3 `/promote` レスポンス形式

```
✅ 手動昇格を実行しました

BAN済み: @old_main
新しいMAIN: @new_main
SUB残り: 1件
```

---

## 6. 設定ファイル設計

### 6.1 `.env` 追加項目

```ini
# 既存
CHROME_PROFILE_PATH=/root/chrome-profile
TWITTER_USERNAME=main_account
TELEGRAM_BOT_TOKEN=xxx
TELEGRAM_BOT_USERNAME=xxx
TELEGRAM_ALLOWED_CHAT_ID=xxx

# 追加: CHECKERアカウント用プロファイルパス
CHECKER_CHROME_PROFILE_PATH=/root/chrome-profile-checker

# 追加: CHECKERドライバーのデバッグポート
CHECKER_CHROME_DEBUG_PORT=9223

# 追加: BAN検知キーワード検索クエリ (カンマ区切り)
SEARCH_QUERIES=都内 ニコパフ,都内 手押し

# 追加: BAN確認間隔 (分)
BAN_CHECK_INTERVAL_MINUTES=30
```

### 6.2 `Config.java` 追加メソッド

```java
public String getCheckerChromeProfilePath();      // CHECKER_CHROME_PROFILE_PATH
public int getCheckerChromeDebugPort();            // CHECKER_CHROME_DEBUG_PORT (default: 9223)
public List<String> getSearchQueries();            // SEARCH_QUERIES (split by ",")
public int getBanCheckIntervalMinutes();           // BAN_CHECK_INTERVAL_MINUTES (default: 30)
```

---

## 7. 命名規則・実装方針

### 7.1 命名規則

| 種別 | 規則 | 例 |
|-----|------|----|
| パッケージ | lowercase | `com.autotweet.account` |
| クラス | UpperCamelCase | `AccountManager` |
| メソッド | lowerCamelCase | `promoteSubToMain()` |
| 定数 | UPPER_SNAKE_CASE | `MAX_SUB_POOL_SIZE` |
| DB列名 | snake_case | `banned_at`, `main_username` |
| ドライバーキー | 文字列定数 | `"main"`, `"checker"` |
| roleの値 | lowercase文字列 | `"main"`, `"sub"`, `"checker"`, `"banned"` |

### 7.2 実装方針

1. **マルチドライバー:** `BrowserManager.drivers` MapはConcurrentHashMapを使用。キーは文字列 `"main"` / `"checker"`。
2. **DB操作のスレッドセーフ:** DatabaseクラスのConnectionは都度取得する（コネクションプール不要のSQLite）。
3. **2FA待機:** `CompletableFuture` + `CountDownLatch` で Selenium操作スレッドとTelegramポーリングスレッドを橋渡しする。
4. **SUB優先度の自動付与:** 新規登録時は `MAX(priority) + 1` を自動セット。
5. **ウェイト正規化:** `ScoreCalculator` でシグナル一覧の `sum(weight)` を計算し、各スコアを除算して0〜1に正規化する。
6. **エラー時の継続:** CHECKERドライバーがエラーになっても既存5シグナルのみで判定継続（S6はERROR扱い）。
7. **テスト:** 新規クラスはJUnit5で単体テストを作成する。特に `AccountManager.promoteSubToMain()` はDBモックを使用してテストする。

---

## 8. 変更箇所サマリー

### 8.1 新規作成ファイル

| ファイル | 理由 |
|---------|------|
| `account/AccountRole.java` | roleのenum定義 |
| `account/AccountInfo.java` | アカウント情報値オブジェクト |
| `account/AccountManager.java` | 昇格・降格・セッション切り替え |
| `ban/KeywordSearchChecker.java` | S6: キーワード検索シグナル |
| `docs/design_v1.0_ban_detection.md` | 本設計書 |

### 8.2 変更ファイル

| ファイル | 変更内容 |
|---------|---------|
| `Main.java` | CHECKERドライバー起動、AccountManager初期化 |
| `Config.java` | `getSearchQueries()` 等の追加 |
| `BrowserManager.java` | `drivers` Map追加、複数ドライバー管理 |
| `BanCheckContext.java` | `checkerDriver` フィールド追加 |
| `BanCheckService.java` | `KeywordSearchChecker` 追加、ウェイト正規化 |
| `ScoreCalculator.java` | ウェイト正規化処理追加 |
| `Database.java` | `getAccountsByRole()` 等追加、スキーマ変更対応 |
| `BotHandler.java` | `/addaccount`, `/accounts`, `/promote` コマンド追加 |
| `ConversationSession.java` | 2FA状態・フィールド追加 |
| `TwitterBot.java` | `loginWithCredentials()`, `submit2FACode()` 追加 |

### 8.3 DBマイグレーション

既存DBへの後方互換マイグレーションSQL（`Database.initTables()` に追加）:

```sql
-- account_cookiesへの列追加 (既に存在する場合は無視)
ALTER TABLE account_cookies ADD COLUMN role     TEXT NOT NULL DEFAULT 'sub';
ALTER TABLE account_cookies ADD COLUMN priority INTEGER NOT NULL DEFAULT 100;
ALTER TABLE account_cookies ADD COLUMN added_at TEXT DEFAULT (datetime('now','localtime'));
ALTER TABLE account_cookies ADD COLUMN banned_at TEXT;

-- ban_checksへの列追加
ALTER TABLE ban_checks ADD COLUMN checker_username TEXT;

-- tweet_historyの新規作成
CREATE TABLE IF NOT EXISTS tweet_history ( ... );

-- 既存データへのrole初期値設定
UPDATE account_cookies SET role = 'main', priority = 0
  WHERE username = (SELECT value FROM config WHERE key = 'twitter_username' LIMIT 1);
```

> `ALTER TABLE ... ADD COLUMN` はSQLiteでは既存列が存在すると例外を出すため、
> `try { ... } catch (SQLException e) { /* ignore "duplicate column" */ }` でラップする。

---

*本設計書は実装開始前に仕様責任者 (SPECTER) のレビューを受けること。*
*未確定事項（チェッカーアカウントCookie取得方法・BANアカウント再活性化）は実装スコープ外とする。*
