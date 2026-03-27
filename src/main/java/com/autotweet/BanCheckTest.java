package com.autotweet;

import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.TimeoutException;

import java.util.List;

/**
 * BanCheckService ユニットテスト（Telegram / Selenium 不要）
 *
 * 実行: mvn exec:java -Dexec.mainClass=com.autotweet.BanCheckTest
 *
 * テストケース一覧:
 *   T01 正常系               : 全シグナルOK → score=0.00 → OK
 *   T02 疑似BAN (WARNING)    : S1 TRIGGERED(0.35) → score=0.35 ≥ 0.30 → WARNING
 *   T03 完全BAN 1回目        : S1+S2+S3+S5 TRIGGERED(0.90) → raw=BANNED, history=1 → WARNING(誤検知防止)
 *   T04 完全BAN 2回目        : 同上 → history=2 → WARNING
 *   T05 完全BAN 3回目 (確定) : 同上 → history=3 → BANNED confirmed=true
 *   T06 誤検知防止            : 別ユーザー 1回 high-score → WARNING (confirmed=false)
 *   T07 ネットワーク障害      : TimeoutException → SignalStatus.TIMEOUT → score不変
 *   T08 DOM変更              : NoSuchElementException → SignalStatus.ERROR → score不変
 *   T09 エラーメッセージ検知  : S4 TRIGGERED(0.10) → score > 0
 *   T10 エンゲージメント異常  : S5 TRIGGERED(0.15) → score > 0
 *   T11 スコア計算精度        : 全シグナル TRIGGERED → score=1.00
 *   T12 DB保存               : check() 後に ban_checks に記録される
 */
public class BanCheckTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        System.out.println("================================================");
        System.out.println("  BanCheckService テスト");
        System.out.println("================================================\n");

        Database db = new Database();

        t01_normalAllOk(db);
        t02_pseudoBanWarning(db);
        t03_fullBan_first(db);
        t04_fullBan_second(db);
        t05_fullBan_confirmed(db);
        t06_falsePositivePrevention(db);
        t07_networkTimeout(db);
        t08_domChange(db);
        t09_errorMessageDetection(db);
        t10_engagementAnomaly(db);
        t11_scoreAccuracy(db);
        t12_dbPersistence(db);

        printSummary();
    }

    // ===================== テストケース =====================

    /** T01: 全シグナル OK → score=0.00 → BanStatus.OK */
    static void t01_normalAllOk(Database db) {
        section("T01 正常系: 全シグナルOK → OK");
        BanCheckService svc = service(db,
                ok("S1", 0.35), ok("S2", 0.25), ok("S3", 0.15), ok("S4", 0.10), ok("S5", 0.15));
        BanCheckResult r = svc.check(ctx("user_t01"));

        assertEq("score", 0.00, round2(r.score()));
        assertEq("status", BanStatus.OK, r.status());
        assertEq("confirmed", false, r.confirmed());
        printResult(r);
    }

    /** T02: S1 TRIGGERED(0.35) → score=0.35 ≥ 0.30 → WARNING */
    static void t02_pseudoBanWarning(Database db) {
        section("T02 疑似BAN: S1 TRIGGERED → WARNING");
        BanCheckService svc = service(db,
                triggered("S1", 0.35), ok("S2", 0.25), ok("S3", 0.15), ok("S4", 0.10), ok("S5", 0.15));
        BanCheckResult r = svc.check(ctx("user_t02"));

        assertEq("score",  0.35, round2(r.score()));
        assertEq("status", BanStatus.WARNING, r.status());
        assertEq("confirmed", false, r.confirmed());
        printResult(r);
    }

    /** T03: 高スコア 1回目 → raw=BANNED だが history=1 → 誤検知防止 → WARNING */
    static void t03_fullBan_first(Database db) {
        section("T03 完全BAN 1回目: raw=BANNED → history不足 → WARNING");
        BanCheckService svc = highScoreService(db);
        BanCheckResult r = svc.check(ctx("user_ban3"));

        assertTrue("score >= 0.70", r.score() >= 0.70);
        assertEq("status",    BanStatus.WARNING, r.status()); // まだ確定なし
        assertEq("confirmed", false, r.confirmed());
        printResult(r);
    }

    /** T04: 同サービス 2回目 → history=2 → まだ WARNING */
    static void t04_fullBan_second(Database db) {
        section("T04 完全BAN 2回目: history=2 → WARNING");
        // T03 で生成した svc は破棄済みなので、同じ DB から新サービス生成（履歴は内部に持つため別インスタンスではリセット）
        // 履歴を共有するため service インスタンスを使い回す必要がある
        BanCheckService svc = highScoreService(db);
        svc.check(ctx("user_ban3_shared")); // 1回目
        BanCheckResult r = svc.check(ctx("user_ban3_shared")); // 2回目

        assertTrue("score >= 0.70", r.score() >= 0.70);
        assertEq("status",    BanStatus.WARNING, r.status()); // 2回 → まだ確定なし
        assertEq("confirmed", false, r.confirmed());
        printResult(r);
    }

    /** T05: 同サービス 3回目 → history=3 → BANNED confirmed=true */
    static void t05_fullBan_confirmed(Database db) {
        section("T05 完全BAN 3回目: history=3 → BANNED confirmed");
        BanCheckService svc = highScoreService(db);
        svc.check(ctx("user_ban_c")); // 1
        svc.check(ctx("user_ban_c")); // 2
        BanCheckResult r = svc.check(ctx("user_ban_c")); // 3

        assertTrue("score >= 0.70",  r.score() >= 0.70);
        assertEq("status",    BanStatus.BANNED, r.status());
        assertEq("confirmed", true, r.confirmed());
        printResult(r);
    }

    /** T06: 別ユーザーで 1回だけ高スコア → BANNED にならない（WARNING） */
    static void t06_falsePositivePrevention(Database db) {
        section("T06 誤検知防止: 1回失敗 → BANNEDにならない");
        BanCheckService svc = highScoreService(db);
        BanCheckResult r = svc.check(ctx("user_fp"));

        assertTrue("score >= 0.70", r.score() >= 0.70);
        assertEq("status",    BanStatus.WARNING, r.status()); // 1回 → WARNING に止まる
        assertEq("confirmed", false, r.confirmed());
        printResult(r);
    }

    /** T07: TimeoutException → SignalStatus.TIMEOUT → スコアに加算されない */
    static void t07_networkTimeout(Database db) {
        section("T07 ネットワーク障害: TimeoutException → TIMEOUT シグナル, スコア不変");
        BanSignalChecker timeoutChecker = new BanSignalChecker() {
            public String signalId() { return "S1:timeout-mock"; }
            public double weight()   { return 0.35; }
            public SignalResult check(BanCheckContext ctx) throws Exception {
                throw new TimeoutException("mock network timeout");
            }
        };
        BanCheckService svc = service(db, timeoutChecker);
        BanCheckResult r = svc.check(ctx("user_t07"));

        assertEq("score", 0.00, round2(r.score())); // timeout はスコア加算なし
        assertEq("signal status", SignalStatus.TIMEOUT, r.signals().get(0).status());
        assertEq("status", BanStatus.OK, r.status());
        printResult(r);
    }

    /** T08: NoSuchElementException → SignalStatus.ERROR → スコアに加算されない */
    static void t08_domChange(Database db) {
        section("T08 DOM変更: NoSuchElementException → ERROR シグナル, スコア不変");
        BanSignalChecker domChecker = new BanSignalChecker() {
            public String signalId() { return "S5:dom-mock"; }
            public double weight()   { return 0.15; }
            public SignalResult check(BanCheckContext ctx) throws Exception {
                throw new NoSuchElementException("mock dom change");
            }
        };
        BanCheckService svc = service(db, domChecker);
        BanCheckResult r = svc.check(ctx("user_t08"));

        assertEq("score", 0.00, round2(r.score())); // error はスコア加算なし
        assertEq("signal status", SignalStatus.ERROR, r.signals().get(0).status());
        printResult(r);
    }

    /** T09: S4（エラーメッセージ） TRIGGERED → score = 0.10 > 0 */
    static void t09_errorMessageDetection(Database db) {
        section("T09 エラーメッセージ検知: S4 TRIGGERED → score上昇");
        BanCheckService svc = service(db,
                ok("S1", 0.35), ok("S2", 0.25), ok("S3", 0.15),
                triggered("S4", 0.10), ok("S5", 0.15));
        BanCheckResult r = svc.check(ctx("user_t09"));

        assertEq("score", 0.10, round2(r.score()));
        assertTrue("score > 0", r.score() > 0);
        printResult(r);
    }

    /** T10: S5（エンゲージメント異常） TRIGGERED → score = 0.15 > 0 */
    static void t10_engagementAnomaly(Database db) {
        section("T10 エンゲージメント異常: S5 TRIGGERED → score上昇");
        BanCheckService svc = service(db,
                ok("S1", 0.35), ok("S2", 0.25), ok("S3", 0.15),
                ok("S4", 0.10), triggered("S5", 0.15));
        BanCheckResult r = svc.check(ctx("user_t10"));

        assertEq("score", 0.15, round2(r.score()));
        assertTrue("score > 0", r.score() > 0);
        printResult(r);
    }

    /** T11: 全シグナル TRIGGERED → score = 1.00 */
    static void t11_scoreAccuracy(Database db) {
        section("T11 スコア計算精度: 全TRIGGERED → score=1.00");
        BanCheckService svc = service(db,
                triggered("S1", 0.35), triggered("S2", 0.25), triggered("S3", 0.15),
                triggered("S4", 0.10), triggered("S5", 0.15));
        BanCheckResult r = svc.check(ctx("user_t11"));

        assertEq("score", 1.00, round2(r.score()));

        // 1回目は BANNED raw だが history=1 → WARNING
        assertEq("status (1st)", BanStatus.WARNING, r.status());
        printResult(r);
    }

    /** T12: DB に ban_checks が保存される */
    static void t12_dbPersistence(Database db) {
        section("T12 DB保存: check() 後に ban_checks に記録");
        int before = db.getRecentBanChecks("user_t12", 10).size();

        BanCheckService svc = service(db, ok("S1", 0.35));
        svc.check(ctx("user_t12"));

        int after = db.getRecentBanChecks("user_t12", 10).size();
        assertTrue("DB行が増えた", after > before);

        List<Database.BanCheckRecord> records = db.getRecentBanChecks("user_t12", 1);
        if (!records.isEmpty()) {
            System.out.println("  保存レコード: score=" + records.get(0).score()
                    + " result=" + records.get(0).result());
        }
        pass("T12 DB保存", "OK");
    }

    // ===================== ヘルパー =====================

    static BanCheckContext ctx(String username) {
        return new BanCheckContext(username, "https://x.com/dummy/status/1234567890123456789", null);
    }

    static BanCheckService service(Database db, BanSignalChecker... checkers) {
        return new BanCheckService(List.of(checkers), db);
    }

    /** 高スコア（≥0.70）を返すサービス: S1+S2+S3+S5 = 0.35+0.25+0.15+0.15 = 0.90 */
    static BanCheckService highScoreService(Database db) {
        return service(db,
                triggered("S1", 0.35), triggered("S2", 0.25),
                triggered("S3", 0.15), ok("S4", 0.10),
                triggered("S5", 0.15));
    }

    /** OK を返すモックチェッカー */
    static BanSignalChecker ok(String id, double weight) {
        return new BanSignalChecker() {
            public String signalId() { return id; }
            public double weight()   { return weight; }
            public SignalResult check(BanCheckContext ctx) {
                return SignalResult.ok(id, weight, "mock ok");
            }
        };
    }

    /** TRIGGERED を返すモックチェッカー */
    static BanSignalChecker triggered(String id, double weight) {
        return new BanSignalChecker() {
            public String signalId() { return id; }
            public double weight()   { return weight; }
            public SignalResult check(BanCheckContext ctx) {
                return SignalResult.triggered(id, weight, "mock triggered");
            }
        };
    }

    static double round2(double v) { return Math.round(v * 100) / 100.0; }

    // ===================== アサーション =====================

    static void assertEq(String label, Object expected, Object actual) {
        if (expected.equals(actual)) {
            pass(label, expected + " ✓");
        } else {
            fail(label, "期待=" + expected + " 実際=" + actual);
        }
    }

    static void assertTrue(String label, boolean cond) {
        if (cond) pass(label, "true ✓");
        else      fail(label, "false (期待=true)");
    }

    static void pass(String label, String msg) {
        pass++;
        System.out.println("  ✅ [PASS] " + label + ": " + msg);
    }

    static void fail(String label, String msg) {
        fail++;
        System.err.println("  ❌ [FAIL] " + label + ": " + msg);
    }

    static void section(String name) {
        System.out.println("\n--- " + name + " ---");
    }

    static void printResult(BanCheckResult r) {
        System.out.printf("  score=%.2f status=%-8s confirmed=%-5b signals=%d%n",
                r.score(), r.status(), r.confirmed(), r.signals().size());
    }

    static void printSummary() {
        System.out.println("\n================================================");
        System.out.printf("  テスト結果: %d 件通過 / %d 件失敗%n", pass, fail);
        System.out.println("================================================");
        if (fail == 0) {
            System.out.println("✅ 全テスト通過");
        } else {
            System.out.println("❌ 失敗あり — 上記ログを確認してください");
            System.exit(1);
        }
    }
}
