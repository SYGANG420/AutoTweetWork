package com.autotweet;

import java.sql.*;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * SQLite によるツイート履歴・予約スケジュール管理
 * DB ファイル: tweets.db（カレントディレクトリ）
 */
public class Database {

    private static final String DB_URL = "jdbc:sqlite:tweets.db";

    public Database() {
        initTables();
    }

    private void initTables() {
        try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS tweets (
                        id         INTEGER PRIMARY KEY AUTOINCREMENT,
                        tweet_url  TEXT NOT NULL,
                        tweet_text TEXT NOT NULL,
                        posted_at  TEXT DEFAULT (datetime('now','localtime')),
                        deleted_at TEXT,
                        status     TEXT DEFAULT 'active'
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS ban_checks (
                        id          INTEGER PRIMARY KEY AUTOINCREMENT,
                        account_id  TEXT NOT NULL,
                        score       REAL NOT NULL,
                        result      TEXT NOT NULL,
                        checked_at  TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS scheduled_tweets (
                        id             INTEGER PRIMARY KEY AUTOINCREMENT,
                        schedule_id    TEXT NOT NULL,
                        chat_id        INTEGER NOT NULL,
                        tweet_content  TEXT NOT NULL,
                        scheduled_time TEXT NOT NULL,
                        status         TEXT DEFAULT 'pending',
                        created_at     TEXT DEFAULT (datetime('now','localtime')),
                        posted_url     TEXT,
                        deleted_at     TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS bot_sessions (
                        chat_id    INTEGER PRIMARY KEY,
                        state_data TEXT NOT NULL,
                        updated_at TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS account_cookies (
                        id        INTEGER PRIMARY KEY AUTOINCREMENT,
                        username  TEXT NOT NULL UNIQUE,
                        cookies   TEXT NOT NULL,
                        saved_at  TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            // Migration: 既存DBへ auth_token / ct0 カラムを追加
            try { stmt.execute("ALTER TABLE account_cookies ADD COLUMN auth_token TEXT"); } catch (SQLException ignored) {}
            try { stmt.execute("ALTER TABLE account_cookies ADD COLUMN ct0 TEXT"); } catch (SQLException ignored) {}
        } catch (SQLException e) {
            System.err.println("[DB] テーブル作成エラー: " + e.getMessage());
        }
    }

    // ===================== tweets テーブル =====================

    public void saveTweet(String url, String text) {
        String sql = "INSERT INTO tweets (tweet_url, tweet_text) VALUES (?, ?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, url);
            ps.setString(2, text);
            ps.executeUpdate();
            System.out.println("[DB] ツイート保存: " + url);
        } catch (SQLException e) {
            System.err.println("[DB] 保存エラー: " + e.getMessage());
        }
    }

    public void markDeleted(String url) {
        String sql = "UPDATE tweets SET status='deleted', deleted_at=datetime('now','localtime') WHERE tweet_url=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, url);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 削除マークエラー: " + e.getMessage());
        }
        // scheduled_tweets 側も更新
        String sql2 = "UPDATE scheduled_tweets SET status='deleted', deleted_at=datetime('now','localtime') WHERE posted_url=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql2)) {
            ps.setString(1, url);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] スケジュール削除マークエラー: " + e.getMessage());
        }
    }

    public List<TweetRecord> getRecentTweets(int limit) {
        String sql = "SELECT tweet_url, tweet_text, posted_at, status FROM tweets ORDER BY id DESC LIMIT ?";
        List<TweetRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                list.add(new TweetRecord(
                        rs.getString("tweet_url"),
                        rs.getString("tweet_text"),
                        rs.getString("posted_at"),
                        rs.getString("status")));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 取得エラー: " + e.getMessage());
        }
        return list;
    }

    // ===================== scheduled_tweets テーブル =====================

    /** 予約ツイートを1件保存 */
    public void saveScheduledTweet(String scheduleId, long chatId, String content, String scheduledTime) {
        String sql = "INSERT INTO scheduled_tweets (schedule_id, chat_id, tweet_content, scheduled_time) VALUES (?,?,?,?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scheduleId);
            ps.setLong(2, chatId);
            ps.setString(3, content);
            ps.setString(4, scheduledTime);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 予約保存エラー: " + e.getMessage());
        }
    }

    /** 予約ツイートを投稿済みに更新 */
    public void markScheduledPosted(long chatId, String scheduledTime, String postedUrl) {
        String sql = "UPDATE scheduled_tweets SET status='posted', posted_url=? WHERE chat_id=? AND scheduled_time=? AND status='pending'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, postedUrl);
            ps.setLong(2, chatId);
            ps.setString(3, scheduledTime);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 投稿済み更新エラー: " + e.getMessage());
        }
    }

    /** 予約ツイートを削除済みに更新（scheduled_tweets側） */
    public void markScheduledDeleted(long chatId, String scheduledTime) {
        String sql = "UPDATE scheduled_tweets SET status='deleted', deleted_at=datetime('now','localtime') WHERE chat_id=? AND scheduled_time=? AND status='posted'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, scheduledTime);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 予約削除マークエラー: " + e.getMessage());
        }
    }

    /** 指定チャットの保留中予約をすべてキャンセル */
    public int cancelAllScheduled(long chatId) {
        String sql = "UPDATE scheduled_tweets SET status='cancelled' WHERE chat_id=? AND status='pending'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 一括キャンセルエラー: " + e.getMessage());
            return 0;
        }
    }

    /** 本日のステータス集計 */
    public ScheduleStatus getTodayStatus(long chatId) {
        String sql = """
                SELECT
                    COUNT(CASE WHEN status='posted'    THEN 1 END),
                    COUNT(CASE WHEN status='pending'   THEN 1 END),
                    COUNT(CASE WHEN status='deleted'   THEN 1 END),
                    MIN(CASE WHEN status='pending' THEN scheduled_time END)
                FROM scheduled_tweets
                WHERE chat_id=? AND date(created_at)=date('now','localtime')
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                return new ScheduleStatus(
                        rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4));
            }
        } catch (SQLException e) {
            System.err.println("[DB] ステータス取得エラー: " + e.getMessage());
        }
        return new ScheduleStatus(0, 0, 0, null);
    }

    /** 保留中の予約一覧（今日以降） */
    public List<PendingItem> getPendingScheduled(long chatId) {
        String sql = """
                SELECT scheduled_time, tweet_content
                FROM scheduled_tweets
                WHERE chat_id=? AND status='pending'
                ORDER BY scheduled_time
                LIMIT 30
                """;
        List<PendingItem> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                list.add(new PendingItem(rs.getString(1), rs.getString(2)));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 予約一覧取得エラー: " + e.getMessage());
        }
        return list;
    }

    /** 今日の予約件数（pending + posted）を返す（50件上限チェック用） */
    public int getTodayTotalScheduled(long chatId) {
        String sql = "SELECT COUNT(*) FROM scheduled_tweets WHERE chat_id=? AND date(created_at)=date('now','localtime') AND status!='cancelled'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            System.err.println("[DB] 件数取得エラー: " + e.getMessage());
        }
        return 0;
    }

    // ===================== bot_sessions テーブル =====================

    /** セッション状態を保存（UPSERT） */
    public void saveSession(long chatId, String stateData) {
        String sql = "INSERT OR REPLACE INTO bot_sessions(chat_id, state_data, updated_at) VALUES(?,?,datetime('now','localtime'))";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, stateData);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] saveSession エラー: " + e.getMessage());
        }
    }

    /** セッション状態を削除（IDLE に戻ったとき） */
    public void deleteSession(long chatId) {
        String sql = "DELETE FROM bot_sessions WHERE chat_id=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] deleteSession エラー: " + e.getMessage());
        }
    }

    /** 全セッションを読み込む（Bot 起動時に復元用） */
    public java.util.Map<Long, String> loadAllSessions() {
        java.util.Map<Long, String> result = new java.util.HashMap<>();
        String sql = "SELECT chat_id, state_data FROM bot_sessions";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.put(rs.getLong("chat_id"), rs.getString("state_data"));
            }
        } catch (SQLException e) {
            System.err.println("[DB] loadAllSessions エラー: " + e.getMessage());
        }
        return result;
    }

    // ===================== account_cookies テーブル =====================

    /** アカウントのCookieを保存（UPSERT） */
    public void saveCookies(String username, String cookiesJson) {
        String sql = "INSERT OR REPLACE INTO account_cookies(username, cookies, saved_at) VALUES(?,?,datetime('now','localtime'))";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, cookiesJson);
            ps.executeUpdate();
            System.out.println("[DB] Cookie保存: @" + username);
        } catch (SQLException e) {
            System.err.println("[DB] Cookie保存エラー: " + e.getMessage());
        }
    }

    /** アカウントのCookieを読み込む（存在しない場合は null） */
    public String loadCookies(String username) {
        String sql = "SELECT cookies FROM account_cookies WHERE username=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) return rs.getString("cookies");
        } catch (SQLException e) {
            System.err.println("[DB] Cookie読込エラー: " + e.getMessage());
        }
        return null;
    }

    /** アカウントのCookieを削除 */
    public boolean deleteCookies(String username) {
        String sql = "DELETE FROM account_cookies WHERE username=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] Cookie削除エラー: " + e.getMessage());
            return false;
        }
    }

    /** 保存済みアカウント一覧を返す */
    public List<AccountRecord> listAccounts() {
        String sql = "SELECT username, saved_at, (auth_token IS NOT NULL AND auth_token != '') AS has_token FROM account_cookies ORDER BY saved_at DESC";
        List<AccountRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new AccountRecord(
                        rs.getString("username"),
                        rs.getString("saved_at"),
                        rs.getInt("has_token") == 1));
            }
        } catch (SQLException e) {
            System.err.println("[DB] アカウント一覧取得エラー: " + e.getMessage());
        }
        return list;
    }

    public record AccountRecord(String username, String savedAt, boolean hasToken) {}

    /** auth_token と ct0 を保存（UPSERT） */
    public void saveTokens(String username, String authToken, String ct0) {
        try (Connection conn = connect()) {
            // 行が存在しなければプレースホルダを挿入
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO account_cookies(username, cookies) VALUES(?, '')")) {
                ps.setString(1, username);
                ps.executeUpdate();
            }
            // トークンを更新
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE account_cookies SET auth_token=?, ct0=?, saved_at=datetime('now','localtime') WHERE username=?")) {
                ps.setString(1, authToken);
                ps.setString(2, ct0);
                ps.setString(3, username);
                ps.executeUpdate();
            }
            System.out.println("[DB] Token保存: @" + username);
        } catch (SQLException e) {
            System.err.println("[DB] Token保存エラー: " + e.getMessage());
        }
    }

    /** auth_token と ct0 を読み込む（存在しない場合は null） */
    public TokenRecord loadTokens(String username) {
        String sql = "SELECT auth_token, ct0 FROM account_cookies WHERE username=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                String auth = rs.getString("auth_token");
                String ct0  = rs.getString("ct0");
                if (auth != null && !auth.isBlank() && ct0 != null && !ct0.isBlank()) {
                    return new TokenRecord(auth, ct0);
                }
            }
        } catch (SQLException e) {
            System.err.println("[DB] Token読込エラー: " + e.getMessage());
        }
        return null;
    }

    public record TokenRecord(String authToken, String ct0) {}

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(DB_URL);
    }

    // ===================== レコードクラス =====================

    // ===================== ban_checks テーブル =====================

    public void saveBanCheck(String accountId, double score, String result) {
        String sql = "INSERT INTO ban_checks (account_id, score, result) VALUES (?,?,?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountId);
            ps.setDouble(2, score);
            ps.setString(3, result);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] BAN記録エラー: " + e.getMessage());
        }
    }

    public List<BanCheckRecord> getRecentBanChecks(String accountId, int limit) {
        String sql = "SELECT account_id, score, result, checked_at FROM ban_checks"
                + " WHERE account_id=? ORDER BY id DESC LIMIT ?";
        List<BanCheckRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountId);
            ps.setInt(2, limit);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                list.add(new BanCheckRecord(
                        rs.getString(1), rs.getDouble(2), rs.getString(3), rs.getString(4)));
            }
        } catch (SQLException e) {
            System.err.println("[DB] BAN履歴取得エラー: " + e.getMessage());
        }
        return list;
    }

    public record BanCheckRecord(String accountId, double score, String result, String checkedAt) {}

    // ===================== レコードクラス =====================

    public record TweetRecord(String url, String text, String postedAt, String status) {
        @Override
        public String toString() {
            String icon = "active".equals(status) ? "✅" : "🗑";
            String shortText = text.length() > 30 ? text.substring(0, 30) + "..." : text;
            return icon + " " + postedAt + "\n" + shortText + "\n" + url;
        }
    }

    public record ScheduleStatus(int posted, int pending, int deleted, String nextTime) {}

    public record PendingItem(String scheduledTime, String content) {
        public String shortContent() {
            String c = content.replaceAll("[\u200B\u200C\u200D\uFEFF]", ""); // 不可視文字除去
            return c.length() > 20 ? c.substring(0, 20) + "..." : c;
        }
    }
}
