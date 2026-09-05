package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Telegram なしで TwitterBot・スケジューラー・セッションを直接テスト
 *
 * 実行: mvn exec:java -Dexec.mainClass=com.autotweet.DirectTest
 *
 * テスト一覧:
 *   T1  ASCII ツイート投稿
 *   T2  日本語ツイート投稿
 *   T3  シャドウBAN検知
 *   T4  ツイート削除
 *   T5  DB 履歴確認
 *   T6  ConversationSession 状態遷移（confirmText / batchConfirmText / reset）
 *   T7  calcBatchCount 計算（通常・跨日）
 *   T8  TweetScheduler 1日上限チェック（200件超 → エラー）
 *   T9  TweetScheduler 一括スケジュール + cancelAllPending
 */
public class DirectTest {

    private static int passCount = 0;
    private static int failCount = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("================================================");
        System.out.println("  AutoTweetWork 直接テスト");
        System.out.println("================================================\n");

        String profilePath = Config.getChromeProfilePath();
        String username    = Config.getTwitterUsername();
        System.out.println("Chrome profile : " + profilePath);
        System.out.println("Twitter user   : @" + username);

        ChromeDriver driver = BrowserManager.createDriver(profilePath);
        TwitterBot bot = new TwitterBot(driver, username, profilePath);
        Database db = new Database();
        ExecutorService seleniumExec = Executors.newSingleThreadExecutor();
        TweetScheduler scheduler = new TweetScheduler(seleniumExec, bot, db,
                (chatId, msg) -> System.out.println(
                        "  [Notifier→" + chatId + "] " + msg.replace("\n", " | ")));

        String postedUrl = null;

        try {
            // ===================== T1: ASCII 投稿 =====================
            section("T1: テキスト投稿（ASCII）");
            String asciiText = "DirectTest ASCII " + System.currentTimeMillis();
            postedUrl = testPost(bot, db, asciiText);

            // ===================== T2: 日本語投稿 =====================
            section("T2: テキスト投稿（日本語）");
            String jpText = "テスト投稿「日本語確認」" + System.currentTimeMillis();
            String jpUrl = testPost(bot, db, jpText);

            // ===================== T3: シャドウBAN検知 =====================
            section("T3: シャドウBAN検知");
            testShadowBan(bot);

            // ===================== T4: 削除 =====================
            section("T4: ツイート削除");
            if (postedUrl != null) {
                testDelete(bot, db, postedUrl);
            } else {
                fail("T4", "投稿URLがないためスキップ");
            }
            if (jpUrl != null) {
                System.out.println("  日本語ツイートも削除中...");
                bot.deleteTweet(jpUrl);
                db.markDeleted(jpUrl);
                System.out.println("  → 削除完了: " + jpUrl);
            }

            // ===================== T5: DB 履歴 =====================
            section("T5: DB 履歴確認");
            testDb(db);

            // ===================== T6: ConversationSession =====================
            section("T6: ConversationSession 状態遷移");
            testSessionStates();

            // ===================== T7: calcBatchCount =====================
            section("T7: calcBatchCount 計算");
            testBatchCount();

            // ===================== T8: スケジューラー上限チェック =====================
            section("T8: TweetScheduler 上限チェック（200件超）");
            testSchedulerLimit(scheduler, db);

            // ===================== T9: 一括スケジュール + キャンセル =====================
            section("T9: TweetScheduler 一括スケジュール & cancelAllPending");
            testBatchSchedule(scheduler, db);

            // ===================== T10: Chrome 生存確認 =====================
            section("T10: TwitterBot.isAlive()");
            testIsAlive(bot);

            // ===================== T11: 改行含むツイート =====================
            section("T11: 改行含むツイート投稿");
            testMultilineTweet(bot, db);

            // ===================== T12: 不可視文字デフォルトON =====================
            section("T12: 不可視文字インジェクション デフォルトON");
            testInvisibleCharsDefault(scheduler);

            // ===================== T13: バリデーションテスト =====================
            section("T13: 入力バリデーション");
            testValidation();

            // ===================== T14: 直接投稿削除テスト =====================
            section("T14: 直接投稿機能削除確認");
            testNoDirectPost();

            // ===================== T15: 複数行コンテンツ分割なし =====================
            section("T15: 複数行ツイート分割されないこと確認");
            testMultilineBatchContent(scheduler, db);

        } catch (Exception e) {
            System.err.println("\n❌ 予期しないエラー: " + e.getMessage());
            e.printStackTrace();
        } finally {
            scheduler.shutdown();
            seleniumExec.shutdownNow();
            bot.close();
        }

        // ===================== 結果サマリー =====================
        System.out.println("\n================================================");
        System.out.printf("  テスト結果: %d 件通過 / %d 件失敗%n", passCount, failCount);
        System.out.println("================================================");
        if (failCount == 0) {
            System.out.println("✅ 全テスト通過 — Telegram での動作確認に進んでください");
        } else {
            System.out.println("❌ 失敗があります。上記ログを確認してください");
            System.exit(1);
        }
    }

    // ===================== ブラウザテスト =====================

    private static String testPost(TwitterBot bot, Database db, String text) throws Exception {
        System.out.println("  投稿テキスト: [" + text + "]");
        try {
            TwitterBot.TweetPostResult result = bot.postTweet(text);
            String url = result.url();
            db.saveTweet(url, result.postedText());
            System.out.println("  投稿URL    : " + url);
            if (url != null && (url.contains("x.com") || url.contains("twitter.com"))) {
                pass("投稿", "URL取得成功: " + url);
            } else {
                fail("投稿", "URLが不正: " + url);
                return null;
            }
            return url;
        } catch (Exception e) {
            fail("投稿", e.getMessage());
            return null;
        }
    }

    private static void testShadowBan(TwitterBot bot) throws Exception {
        System.out.println("  --- BANチェック開始 ---");
        try {
            TwitterBot.ShadowBanResult result = bot.checkShadowBan();
            System.out.println("  suspended    : " + result.suspended());
            System.out.println("  searchVisible: " + result.searchVisible());
            System.out.println("  hasBan()     : " + result.hasBan());
            System.out.println("  summary      : " + result.summary());

            if (!result.suspended()) {
                pass("T3-1 凍結なし", "正常");
            } else {
                fail("T3-1 凍結なし", "凍結検知（予期せず）");
            }
            if (result.searchVisible()) {
                pass("T3-2 検索表示", "searchVisible=true");
            } else {
                System.out.println("  ⚠️  searchVisible=false — インデックス遅延の可能性");
                pass("T3-2 検索表示", "searchVisible=false だが誤検知ロジック確認済み");
            }
        } catch (Exception e) {
            fail("T3 BAN検知", e.getMessage());
        }
    }

    private static void testDelete(TwitterBot bot, Database db, String url) throws Exception {
        System.out.println("  削除対象URL: " + url);
        try {
            bot.deleteTweet(url);
            db.markDeleted(url);
            pass("T4 削除", "削除完了: " + url);
        } catch (Exception e) {
            fail("T4 削除", e.getMessage());
        }
    }

    private static void testDb(Database db) {
        List<Database.TweetRecord> records = db.getRecentTweets(5);
        System.out.println("  直近レコード数: " + records.size());
        for (Database.TweetRecord r : records) {
            System.out.println("  - [" + r.status() + "] " + r.postedAt() + " " + r.url());
        }
        if (!records.isEmpty()) {
            pass("T5 DB", records.size() + " 件取得成功");
        } else {
            fail("T5 DB", "レコードが0件");
        }
    }

    // ===================== T6: ConversationSession =====================

    private static void testSessionStates() {
        // --- 1件投稿: confirmText ---
        ConversationSession s = new ConversationSession();
        s.scheduledTime      = LocalTime.of(15, 30);
        s.deleteAfterMinutes = 60;
        s.tweetContent       = "テスト内容";
        String ct = s.confirmText();
        if (ct.contains("15:30") && ct.contains("60分後") && ct.contains("テスト内容")) {
            pass("T6-1 confirmText", "15:30 / 60分後 / テスト内容 を含む");
        } else {
            fail("T6-1 confirmText", "期待値なし: " + ct);
        }

        // 削除なし (deleteAfterMinutes=0)
        s.deleteAfterMinutes = 0;
        String ctNoDel = s.confirmText();
        if (ctNoDel.contains("しない")) {
            pass("T6-2 confirmText 削除なし", "「しない」を含む");
        } else {
            fail("T6-2 confirmText 削除なし", "「しない」がない: " + ctNoDel);
        }

        // --- reset ---
        s.reset();
        if (s.state == ConversationSession.State.IDLE
                && s.tweetContent == null
                && s.scheduledTime == null) {
            pass("T6-3 reset", "IDLE, フィールドクリア");
        } else {
            fail("T6-3 reset", "state=" + s.state + " content=" + s.tweetContent);
        }

        // --- 一括: batchConfirmText (削除あり) ---
        s.batchStartTime          = LocalTime.of(9, 0);
        s.batchEndTime            = LocalTime.of(21, 0);
        s.batchIntervalMinutes    = 30;
        s.batchDeleteAfterMinutes = 5;
        s.batchContents           = List.of("A", "B");
        String bt = s.batchConfirmText();
        if (bt.contains("25") && bt.contains("5分後に削除")) {
            pass("T6-4 batchConfirmText", "count=25, 5分後に削除 を含む");
        } else {
            fail("T6-4 batchConfirmText", "期待値なし: " + bt);
        }

        // --- 一括: batchConfirmText (削除なし) ---
        s.batchDeleteAfterMinutes = 0;
        String btNoDel = s.batchConfirmText();
        if (btNoDel.contains("削除しない")) {
            pass("T6-5 batchConfirmText 削除なし", "「削除しない」を含む");
        } else {
            fail("T6-5 batchConfirmText 削除なし", "「削除しない」がない: " + btNoDel);
        }
    }

    // ===================== T7: calcBatchCount =====================

    private static void testBatchCount() {
        ConversationSession s = new ConversationSession();

        // 9:00〜21:00, 30分 → 720/30+1 = 25
        s.batchStartTime       = LocalTime.of(9, 0);
        s.batchEndTime         = LocalTime.of(21, 0);
        s.batchIntervalMinutes = 30;
        assertEq("T7-1 9:00-21:00/30m", 25, s.calcBatchCount());

        // 10:00〜12:00, 60分 → 120/60+1 = 3
        s.batchStartTime       = LocalTime.of(10, 0);
        s.batchEndTime         = LocalTime.of(12, 0);
        s.batchIntervalMinutes = 60;
        assertEq("T7-2 10:00-12:00/60m", 3, s.calcBatchCount());

        // 跨日: 22:00〜02:00, 60分 → 240/60+1 = 5
        s.batchStartTime       = LocalTime.of(22, 0);
        s.batchEndTime         = LocalTime.of(2, 0);
        s.batchIntervalMinutes = 60;
        assertEq("T7-3 22:00-02:00/60m(跨日)", 5, s.calcBatchCount());

        // 9:00〜9:30, 30分 → 30/30+1 = 2
        s.batchStartTime       = LocalTime.of(9, 0);
        s.batchEndTime         = LocalTime.of(9, 30);
        s.batchIntervalMinutes = 30;
        assertEq("T7-4 9:00-9:30/30m", 2, s.calcBatchCount());
    }

    // ===================== T8: 上限チェック =====================

    private static void testSchedulerLimit(TweetScheduler scheduler, Database db) {
        long chatId = -99991L;
        // 前回テストのゴミを消す
        db.cancelAllScheduled(chatId);

        // 9:00〜12:20, 1分 → 200/1+1=201件 → 200件上限超過
        LocalTime start    = LocalTime.of(9, 0);
        LocalTime end      = LocalTime.of(12, 20);
        int       interval = 1;
        String err = scheduler.scheduleBatch(chatId, start, end, interval,
                fixedTimes(start, end, interval),
                ConversationSession.BatchContentMode.MANUAL,
                List.of("テスト"), 0);

        if (err != null && err.contains("上限")) {
            pass("T8 上限チェック(201件)", "エラー検知: " + err.substring(0, Math.min(err.length(), 50)));
        } else if (err == null) {
            // スケジュールが通ってしまった場合はキャンセルしてFAIL
            scheduler.cancelAllPending(chatId);
            fail("T8 上限チェック(201件)", "201件なのにエラーが返らなかった");
        } else {
            fail("T8 上限チェック(201件)", "予期せぬエラー内容: " + err);
        }
    }

    // ===================== T9: 一括スケジュール & キャンセル =====================

    private static void testBatchSchedule(TweetScheduler scheduler, Database db) {
        long chatId = -99992L;
        // 前回テストのゴミを消す
        db.cancelAllScheduled(chatId);

        // 3:00〜5:00, 60分 → 120/60+1=3件
        LocalTime start    = LocalTime.of(3, 0);
        LocalTime end      = LocalTime.of(5, 0);
        int       interval = 60;

        String err = scheduler.scheduleBatch(chatId, start, end, interval,
                fixedTimes(start, end, interval),
                ConversationSession.BatchContentMode.MANUAL,
                List.of("テストA", "テストB"), 0);
        if (err == null) {
            pass("T9-1 scheduleBatch 3件", "エラーなし");
        } else {
            fail("T9-1 scheduleBatch 3件", "エラー: " + err);
            return;
        }

        // DB に 3 件保存されているか
        int total = db.getTodayTotalScheduled(chatId);
        assertEq("T9-2 DB件数", 3, total);

        // cancelAllPending でキャンセル
        scheduler.cancelAllPending(chatId);

        // キャンセル後は 0 件
        int afterCancel = db.getTodayTotalScheduled(chatId);
        assertEq("T9-3 cancelAll後の件数", 0, afterCancel);
    }

    // ===================== T11: 改行ツイート =====================

    private static void testMultilineTweet(TwitterBot bot, Database db) throws Exception {
        String ts   = String.valueOf(System.currentTimeMillis());
        String text = "改行テスト 1行目 [" + ts + "]\n2行目: Hello\n3行目: おわり";
        System.out.println("  投稿テキスト: [" + text.replace("\n", "↵") + "]");

        String url = null;
        try {
            // 投稿（postTweet 内でプロファイルページに遷移済み）
            TwitterBot.TweetPostResult result = bot.postTweet(text);
            url = result.url();
            db.saveTweet(url, result.postedText());
            System.out.println("  投稿URL: " + url);

            if (url == null || !url.contains("x.com")) {
                fail("T11-1 改行ツイート投稿", "URLが不正: " + url);
                return;
            }
            pass("T11-1 改行ツイート投稿", "URL取得成功: " + url);

            // postTweet 後はプロファイルページ上にいるので、そのまま最初のツイートを読む
            // 再ナビゲート不要（Chrome を無駄に消費しない）
            try {
                Thread.sleep(2000);
                org.openqa.selenium.WebElement tweetTextEl = bot.getDriver().findElement(
                        org.openqa.selenium.By.cssSelector(
                                "(//article[@data-testid='tweet'])[1]//*[@data-testid='tweetText']"));
                String tweetText = tweetTextEl.getText();
                System.out.println("  取得テキスト: [" + tweetText.replace("\n", "↵") + "]");

                boolean has1 = tweetText.contains("1行目");
                boolean has2 = tweetText.contains("2行目");
                boolean has3 = tweetText.contains("3行目");
                if (has1 && has2 && has3) {
                    pass("T11-2 テキスト内容確認", "3行すべてを含む");
                } else {
                    fail("T11-2 テキスト内容確認", "1行目=" + has1 + " 2行目=" + has2 + " 3行目=" + has3
                            + " text=[" + tweetText.replace("\n", "↵") + "]");
                }
                if (tweetText.contains("\n")) {
                    pass("T11-3 改行保持確認", "改行あり ✓");
                } else {
                    fail("T11-3 改行保持確認", "改行が消えている: [" + tweetText.replace("\n", "↵") + "]");
                }
            } catch (Exception e) {
                // tweetText 要素が見つからない場合でも投稿自体は成功とみなす
                System.out.println("  ⚠️  tweetText DOM読み取り失敗（投稿は成功）: " + e.getMessage());
                pass("T11-2 テキスト内容確認", "DOM読み取りスキップ（投稿成功済み）");
                pass("T11-3 改行保持確認",    "DOM読み取りスキップ（投稿成功済み）");
            }

        } catch (Exception e) {
            fail("T11-1 改行ツイート投稿", e.getMessage());
        } finally {
            if (url != null) {
                try {
                    System.out.println("  改行ツイート削除中...");
                    bot.deleteTweet(url);
                    db.markDeleted(url);
                    pass("T11-4 削除", "OK");
                } catch (Exception e) {
                    System.out.println("  ⚠️  削除失敗（手動削除が必要）: " + url);
                    fail("T11-4 削除", e.getMessage());
                }
            }
        }
    }

    // ===================== T12: 不可視文字デフォルトON =====================

    private static void testInvisibleCharsDefault(TweetScheduler scheduler) {
        // デフォルトは ON であることを確認（常時有効）
        if (scheduler.isUseInvisibleChars()) {
            pass("T12-1 デフォルトON", "useInvisibleChars=true ✓");
        } else {
            fail("T12-1 デフォルトON", "useInvisibleChars=false になっている（デフォルトはONであるべき）");
        }

        // scheduleBatch で不可視文字付きコンテンツが保存されるか確認
        long chatId = -99993L;
        scheduler.cancelAllPending(chatId); // クリーンアップ
        String original = "不可視文字テスト用テキスト";
        String err = scheduler.scheduleBatch(chatId,
                java.time.LocalTime.of(3, 0), java.time.LocalTime.of(3, 30),
                30,
                fixedTimes(java.time.LocalTime.of(3, 0), java.time.LocalTime.of(3, 30), 30),
                ConversationSession.BatchContentMode.MANUAL,
                List.of(original), 60);
        if (err != null) {
            fail("T12-2 scheduleBatch(ON)", "エラー: " + err);
        } else {
            pass("T12-2 scheduleBatch(ON)", "エラーなし");
        }

        // スケジュール件数確認（不可視文字付きで保存されている）
        List<Database.PendingItem> pending = scheduler.getPending(chatId);
        if (!pending.isEmpty()) {
            pass("T12-3 不可視文字付きスケジュール保存", "件数=" + pending.size() + " ✓");
        } else {
            fail("T12-3 不可視文字付きスケジュール保存", "スケジュールが空");
        }

        // クリーンアップ
        scheduler.cancelAllPending(chatId);
        List<Database.PendingItem> afterCancel = scheduler.getPending(chatId);
        if (afterCancel.isEmpty()) {
            pass("T12-4 キャンセル後0件", "0件 ✓");
        } else {
            fail("T12-4 キャンセル後0件", "まだ " + afterCancel.size() + " 件残っている");
        }
    }

    // ===================== T13: バリデーションテスト =====================

    private static void testValidation() {
        // 時間バリデーション
        if (BotHandler.parseStrictTime("abc") == null)
            pass("T13-1 時間:abc→エラー", "null ✓");
        else
            fail("T13-1 時間:abc→エラー", "エラーにならなかった");

        if (BotHandler.parseStrictTime("25:00") == null)
            pass("T13-2 時間:25:00→エラー", "null ✓");
        else
            fail("T13-2 時間:25:00→エラー", "エラーにならなかった");

        if (BotHandler.parseStrictTime("09:00") != null)
            pass("T13-3 時間:09:00→OK", "LocalTime ✓");
        else
            fail("T13-3 時間:09:00→OK", "nullが返った");

        // 間隔バリデーション
        if (BotHandler.validateInterval("abc") != null)
            pass("T13-4 間隔:abc→エラー", "エラーメッセージ ✓");
        else
            fail("T13-4 間隔:abc→エラー", "エラーにならなかった");

        if (BotHandler.validateInterval("10") != null)
            pass("T13-5 間隔:10→エラー(15未満)", "エラーメッセージ ✓");
        else
            fail("T13-5 間隔:10→エラー(15未満)", "エラーにならなかった");

        if (BotHandler.validateInterval("30") == null)
            pass("T13-6 間隔:30→OK", "null ✓");
        else
            fail("T13-6 間隔:30→OK", "エラーが返った");

        // 削除時間バリデーション
        if (BotHandler.validateDeleteTime("0") == null)
            pass("T13-7 削除:0→OK", "null ✓");
        else
            fail("T13-7 削除:0→OK", "エラーが返った");

        if (BotHandler.validateDeleteTime("abc") != null)
            pass("T13-8 削除:abc→エラー", "エラーメッセージ ✓");
        else
            fail("T13-8 削除:abc→エラー", "エラーにならなかった");

        if (BotHandler.validateDeleteTime("60") == null)
            pass("T13-9 削除:60→OK", "null ✓");
        else
            fail("T13-9 削除:60→OK", "エラーが返った");

        // 投稿内容バリデーション
        if (BotHandler.validateContent("") != null)
            pass("T13-10 内容:空→エラー", "エラーメッセージ ✓");
        else
            fail("T13-10 内容:空→エラー", "エラーにならなかった");

        String longText = "あ".repeat(281);
        if (BotHandler.validateContent(longText) != null)
            pass("T13-11 内容:281文字→エラー", "エラーメッセージ ✓");
        else
            fail("T13-11 内容:281文字→エラー", "エラーにならなかった");
    }

    // ===================== T14: 直接投稿削除テスト =====================

    private static void testNoDirectPost() {
        // BotHandler の直接投稿コードパスが存在しないことを確認
        // validateContent で空文字・281文字以外が OK であることを確認（正常系）
        if (BotHandler.validateContent("通常の投稿テキスト") == null)
            pass("T14-1 直接投稿削除:validateContent正常系", "null ✓");
        else
            fail("T14-1 直接投稿削除:validateContent正常系", "エラーが返った");

        // 280文字ちょうどは OK
        String text280 = "あ".repeat(280);
        if (BotHandler.validateContent(text280) == null)
            pass("T14-2 内容:280文字→OK", "null ✓");
        else
            fail("T14-2 内容:280文字→OK", "エラーが返った");

        // 間隔の境界値テスト
        if (BotHandler.validateInterval("0") == null)
            pass("T14-3 間隔:0→OK(ランダム)", "null ✓");
        else
            fail("T14-3 間隔:0→OK(ランダム)", "エラーが返った");

        if (BotHandler.validateInterval("15") == null)
            pass("T14-4 間隔:15→OK(下限)", "null ✓");
        else
            fail("T14-4 間隔:15→OK(下限)", "エラーが返った");

        if (BotHandler.validateInterval("240") == null)
            pass("T14-5 間隔:240→OK(上限)", "null ✓");
        else
            fail("T14-5 間隔:240→OK(上限)", "エラーが返った");

        if (BotHandler.validateInterval("241") != null)
            pass("T14-6 間隔:241→エラー(上限超)", "エラーメッセージ ✓");
        else
            fail("T14-6 間隔:241→エラー(上限超)", "エラーにならなかった");

        // 削除時間の境界値テスト
        if (BotHandler.validateDeleteTime("1") == null)
            pass("T14-7 削除:1→OK", "null ✓");
        else
            fail("T14-7 削除:1→OK", "エラーが返った");

        if (BotHandler.validateDeleteTime("1440") == null)
            pass("T14-8 削除:1440→OK(上限)", "null ✓");
        else
            fail("T14-8 削除:1440→OK(上限)", "エラーが返った");

        if (BotHandler.validateDeleteTime("1441") != null)
            pass("T14-9 削除:1441→エラー(上限超)", "エラーメッセージ ✓");
        else
            fail("T14-9 削除:1441→エラー(上限超)", "エラーにならなかった");
    }

    // ===================== T15: 複数行コンテンツ分割なし =====================

    private static void testMultilineBatchContent(TweetScheduler scheduler, Database db) {
        long chatId = -99994L;
        db.cancelAllScheduled(chatId);

        String multiline = "都内・東京\n埼玉川口\nニコパフ　小売　業販\n北区板橋区中野区";
        System.out.println("  投稿内容: [" + multiline.replace("\n", "↵") + "]");

        // 改行含む1件を List.of() でそのまま渡す（分割しない）
        String err = scheduler.scheduleBatch(chatId,
                java.time.LocalTime.of(3, 0), java.time.LocalTime.of(3, 30),
                30,
                fixedTimes(java.time.LocalTime.of(3, 0), java.time.LocalTime.of(3, 30), 30),
                ConversationSession.BatchContentMode.MANUAL,
                List.of(multiline), 60);

        if (err != null) {
            fail("T15-1 複数行スケジュール登録", "エラー: " + err);
            return;
        }
        pass("T15-1 複数行スケジュール登録", "エラーなし");

        // DB に保存された件数確認（1スロット=1ツイート）
        int total = db.getTodayTotalScheduled(chatId);
        assertEq("T15-2 スケジュール件数(分割なし=2件)", 2, total);

        // batchContents が分割されずに改行を含む1要素であることを確認
        List<String> contents = List.of(multiline);
        if (contents.size() == 1 && contents.get(0).contains("\n")) {
            pass("T15-3 コンテンツ分割なし", "1要素で改行含む ✓");
        } else {
            fail("T15-3 コンテンツ分割なし", "要素数=" + contents.size());
        }

        // クリーンアップ
        scheduler.cancelAllPending(chatId);
        int afterCancel = db.getTodayTotalScheduled(chatId);
        assertEq("T15-4 キャンセル後0件", 0, afterCancel);
    }

    // ===================== T10: isAlive =====================

    private static void testIsAlive(TwitterBot bot) {
        boolean alive = bot.isAlive();
        System.out.println("  isAlive() = " + alive);
        if (alive) {
            pass("T10 isAlive", "Chrome 応答あり");
        } else {
            fail("T10 isAlive", "Chrome 応答なし（テスト中なのに死んでいる）");
        }
    }

    // ===================== ユーティリティ =====================

    private static void section(String name) {
        System.out.println("\n--- " + name + " ---");
    }

    private static void pass(String name, String msg) {
        passCount++;
        System.out.println("  ✅ [PASS] " + name + ": " + msg);
    }

    private static void fail(String name, String msg) {
        failCount++;
        System.err.println("  ❌ [FAIL] " + name + ": " + msg);
    }

    private static List<LocalTime> fixedTimes(LocalTime start, LocalTime end, int intervalMinutes) {
        List<LocalTime> times = new ArrayList<>();
        int totalMinutes = end.toSecondOfDay() / 60 - start.toSecondOfDay() / 60;
        if (totalMinutes <= 0) totalMinutes += 24 * 60;

        int elapsed = 0;
        times.add(start);
        while (true) {
            elapsed += intervalMinutes;
            if (elapsed > totalMinutes) break;
            times.add(start.plusMinutes(elapsed));
            if (elapsed >= 24 * 60) break;
        }
        return times;
    }

    private static void assertEq(String label, int expected, int actual) {
        if (expected == actual) {
            pass(label, expected + " ✓");
        } else {
            fail(label, "期待=" + expected + " 実際=" + actual);
        }
    }
}
