package com.autotweet;

import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.TimeoutException;
import org.openqa.selenium.WebDriver;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * シャドウBAN検知サービス（メインオーケストレーター）
 *
 * - DI コンストラクタでモックチェッカーを注入してユニットテスト可能
 * - createProduction() で実際の Selenium チェッカーを生成
 * - リトライ最大3回（transient エラーのみ）
 * - スレッドセーフ（ConcurrentHashMap + BanCheckHistory synchronized）
 */
public class BanCheckService {

    private static final int MAX_RETRIES = 3;

    private final List<BanSignalChecker> checkers;
    private final ScoreCalculator calculator;
    private final Map<String, BanCheckHistory> histories;
    private final Database db; // nullable

    // ---- コンストラクタ ----

    /** テスト・DI 用: チェッカーリストを外部から注入 */
    public BanCheckService(List<BanSignalChecker> checkers, Database db) {
        this.checkers   = List.copyOf(checkers);
        this.calculator = new ScoreCalculator();
        this.histories  = new ConcurrentHashMap<>();
        this.db         = db;
    }

    /** 本番用ファクトリ */
    public static BanCheckService createProduction(Database db) {
        List<BanSignalChecker> prod = List.of(
                new SearchChecker(),
                new PublicVisibilityChecker(),
                new PostValidator(),
                new ErrorDetector(),
                new EngagementTracker()
        );
        return new BanCheckService(prod, db);
    }

    // ---- メインチェック ----

    public BanCheckResult check(BanCheckContext ctx) {
        List<SignalResult> results = new ArrayList<>();

        for (BanSignalChecker checker : checkers) {
            results.add(checkWithRetry(checker, ctx));
        }

        double score       = calculator.calculate(results);
        BanStatus rawStatus = calculator.rawStatus(score);

        BanCheckHistory history = histories.computeIfAbsent(ctx.username, k -> new BanCheckHistory());
        history.record(score);

        BanStatus finalStatus = history.applyHistory(rawStatus);
        boolean confirmed     = history.isConfirmedBanned();

        BanCheckResult result = new BanCheckResult(
                ctx.username, score, finalStatus,
                List.copyOf(results), confirmed, LocalDateTime.now());

        if (db != null) db.saveBanCheck(ctx.username, score, finalStatus.name());

        return result;
    }

    // ---- Telegram 通知フォーマット ----

    public String formatNotification(BanCheckResult r) {
        int pct = (int) (r.score() * 100);
        return switch (r.status()) {
            case OK ->
                    "✅ 正常（シャドウBANなし）\nBAN確率：" + pct + "%";
            case WARNING ->
                    "⚠️ 異常を検知\nBAN確率：" + pct + "%\n\n📊 詳細:\n" + r.signalDetail();
            case BANNED ->
                    "🚫 シャドウBANの可能性が高い\nBAN確率：" + pct + "%"
                    + (r.confirmed() ? "\n🔴 3回連続確認済み" : "")
                    + "\n\n[🔄 切替] /switch\n[🔑 再ログイン] /relogin\n[⏸ 停止] /cancel_all"
                    + "\n\n📊 詳細:\n" + r.signalDetail();
            case ERROR ->
                    "❌ チェックエラー\n" + r.signalDetail();
        };
    }

    // ---- 履歴操作（テスト用） ----

    public void resetHistory(String username) { histories.remove(username); }

    public BanCheckHistory getHistory(String username) {
        return histories.computeIfAbsent(username, k -> new BanCheckHistory());
    }

    // ---- 内部: リトライ付きチェック ----

    private SignalResult checkWithRetry(BanSignalChecker checker, BanCheckContext ctx) {
        Exception lastEx = null;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return checker.check(ctx);

            } catch (TimeoutException e) {
                // ネットワーク障害 → timeout として即座に返す（リトライしない）
                return SignalResult.timeout(checker.signalId(), checker.weight(),
                        "タイムアウト: " + shortMsg(e));

            } catch (NoSuchElementException e) {
                // DOM 変更 → error として即座に返す（リトライしない）
                return SignalResult.error(checker.signalId(), checker.weight(),
                        "DOM要素が見つからない: " + shortMsg(e));

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return SignalResult.error(checker.signalId(), checker.weight(), "割り込み");

            } catch (Exception e) {
                lastEx = e;
                if (attempt < MAX_RETRIES) {
                    try { Thread.sleep(500L * attempt); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        String msg = lastEx != null ? shortMsg(lastEx) : "不明なエラー";
        return SignalResult.error(checker.signalId(), checker.weight(),
                "リトライ上限到達(" + MAX_RETRIES + "回): " + msg);
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null) return "null";
        return m.split("\n")[0];
    }
}
