package com.autotweet;

import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
                    CREATE TABLE IF NOT EXISTS schedule_preferences (
                        chat_id              INTEGER NOT NULL,
                        account_name         TEXT NOT NULL,
                        interval_minutes     INTEGER NOT NULL,
                        delete_after_minutes INTEGER NOT NULL,
                        content_mode         TEXT NOT NULL,
                        updated_at           TEXT DEFAULT (datetime('now','localtime')),
                        PRIMARY KEY(chat_id, account_name)
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS accounts (
                        name         TEXT PRIMARY KEY,
                        profile_path TEXT NOT NULL,
                        is_current   INTEGER NOT NULL DEFAULT 0,
                        created_at   TEXT DEFAULT (datetime('now','localtime')),
                        updated_at   TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS part2_templates (
                        template_index INTEGER PRIMARY KEY,
                        content        TEXT NOT NULL,
                        content_hash   TEXT NOT NULL,
                        active         INTEGER NOT NULL DEFAULT 1,
                        updated_at     TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS greetings (
                        id         INTEGER PRIMARY KEY AUTOINCREMENT,
                        text       TEXT NOT NULL,
                        created_at TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS account_template_state (
                        account_name     TEXT PRIMARY KEY,
                        next_part2_index INTEGER NOT NULL DEFAULT 1,
                        updated_at       TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS account_post_state (
                        account_name         TEXT PRIMARY KEY,
                        last_greeting_id     INTEGER,
                        updated_at           TEXT DEFAULT (datetime('now','localtime'))
                    )
                    """);
            ensureColumn(conn, "scheduled_tweets", "target_at", "target_at TEXT");
            ensureColumn(conn, "scheduled_tweets", "delete_after_minutes", "delete_after_minutes INTEGER NOT NULL DEFAULT 0");
            ensureColumn(conn, "scheduled_tweets", "content_mode", "content_mode TEXT NOT NULL DEFAULT 'MANUAL'");
        } catch (SQLException e) {
            System.err.println("[DB] テーブル作成エラー: " + e.getMessage());
        }
    }

    // ===================== accounts テーブル =====================

    private void ensureColumn(Connection conn, String table, String column, String definition) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("ALTER TABLE " + table + " ADD COLUMN " + definition);
        }
    }

    public void ensureInitialAccount(String name, String profilePath) {
        if (name == null || name.isBlank() || profilePath == null || profilePath.isBlank()) return;

        String normalized = normalizeAccountName(name);
        String insertSql = """
                INSERT OR IGNORE INTO accounts (name, profile_path, is_current)
                VALUES (?, ?, CASE WHEN (SELECT COUNT(*) FROM accounts WHERE is_current=1)=0 THEN 1 ELSE 0 END)
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, normalized);
            ps.setString(2, profilePath);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 初期アカウント登録エラー: " + e.getMessage());
        }

        if (getCurrentAccount() == null) {
            setCurrentAccount(normalized);
        }
    }

    public boolean addAccount(String name, String profilePath) {
        String sql = "INSERT OR IGNORE INTO accounts (name, profile_path, is_current) VALUES (?, ?, 0)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizeAccountName(name));
            ps.setString(2, profilePath);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] アカウント登録エラー: " + e.getMessage());
            return false;
        }
    }

    public boolean removeAccount(String name) {
        String sql = "DELETE FROM accounts WHERE name=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizeAccountName(name));
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] アカウント削除エラー: " + e.getMessage());
            return false;
        }
    }

    public boolean setCurrentAccount(String name) {
        String normalized = normalizeAccountName(name);
        try (Connection conn = connect()) {
            conn.setAutoCommit(false);
            try (PreparedStatement exists = conn.prepareStatement("SELECT 1 FROM accounts WHERE name=?")) {
                exists.setString(1, normalized);
                try (ResultSet rs = exists.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return false;
                    }
                }
            }
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE accounts SET is_current=0");
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE accounts SET is_current=1, updated_at=datetime('now','localtime') WHERE name=?")) {
                ps.setString(1, normalized);
                ps.executeUpdate();
            }
            conn.commit();
            return true;
        } catch (SQLException e) {
            System.err.println("[DB] 現在アカウント更新エラー: " + e.getMessage());
            return false;
        }
    }

    public AccountRecord getAccount(String name) {
        String sql = "SELECT name, profile_path, is_current FROM accounts WHERE name=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizeAccountName(name));
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                return new AccountRecord(rs.getString(1), rs.getString(2), rs.getInt(3) == 1);
            }
        } catch (SQLException e) {
            System.err.println("[DB] アカウント取得エラー: " + e.getMessage());
        }
        return null;
    }

    public AccountRecord getCurrentAccount() {
        String sql = "SELECT name, profile_path, is_current FROM accounts WHERE is_current=1 LIMIT 1";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return new AccountRecord(rs.getString(1), rs.getString(2), rs.getInt(3) == 1);
            }
        } catch (SQLException e) {
            System.err.println("[DB] 現在アカウント取得エラー: " + e.getMessage());
        }
        return null;
    }

    public List<AccountRecord> getAccounts() {
        String sql = "SELECT name, profile_path, is_current FROM accounts ORDER BY name";
        List<AccountRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new AccountRecord(rs.getString(1), rs.getString(2), rs.getInt(3) == 1));
            }
        } catch (SQLException e) {
            System.err.println("[DB] アカウント一覧取得エラー: " + e.getMessage());
        }
        return list;
    }

    private String normalizeAccountName(String name) {
        return name == null ? "" : name.trim().replaceFirst("^@", "");
    }

    // ===================== part2_templates / greetings =====================

    public TemplateSyncResult syncPart2Templates(List<String> contents) {
        int inserted = 0;
        int updated = 0;
        int deactivated = 0;

        Map<Integer, TemplateRow> existing = new HashMap<>();
        try (Connection conn = connect()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT template_index, content, content_hash, active FROM part2_templates");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    existing.put(rs.getInt("template_index"), new TemplateRow(
                            rs.getString("content"),
                            rs.getString("content_hash"),
                            rs.getInt("active") == 1));
                }
            }

            conn.setAutoCommit(false);
            Set<Integer> desiredIndexes = new HashSet<>();
            for (int i = 0; i < contents.size(); i++) {
                int templateIndex = i + 1;
                String content = contents.get(i);
                String hash = sha256(content);
                desiredIndexes.add(templateIndex);

                TemplateRow row = existing.get(templateIndex);
                if (row == null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO part2_templates(template_index, content, content_hash, active, updated_at)
                            VALUES(?,?,?,?,datetime('now','localtime'))
                            """)) {
                        ps.setInt(1, templateIndex);
                        ps.setString(2, content);
                        ps.setString(3, hash);
                        ps.setInt(4, 1);
                        ps.executeUpdate();
                        inserted++;
                    }
                } else if (!row.contentHash().equals(hash) || !row.content().equals(content) || !row.active()) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE part2_templates
                            SET content=?, content_hash=?, active=1, updated_at=datetime('now','localtime')
                            WHERE template_index=?
                            """)) {
                        ps.setString(1, content);
                        ps.setString(2, hash);
                        ps.setInt(3, templateIndex);
                        ps.executeUpdate();
                        updated++;
                    }
                }
            }

            for (Map.Entry<Integer, TemplateRow> entry : existing.entrySet()) {
                if (!desiredIndexes.contains(entry.getKey()) && entry.getValue().active()) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE part2_templates
                            SET active=0, updated_at=datetime('now','localtime')
                            WHERE template_index=?
                            """)) {
                        ps.setInt(1, entry.getKey());
                        ps.executeUpdate();
                        deactivated++;
                    }
                }
            }

            conn.commit();
        } catch (SQLException e) {
            System.err.println("[DB] part2テンプレート同期エラー: " + e.getMessage());
        }

        int activeTotal = getActivePart2TemplateCount();
        return new TemplateSyncResult(activeTotal, inserted, updated, deactivated);
    }

    public int getActivePart2TemplateCount() {
        String sql = "SELECT COUNT(*) FROM part2_templates WHERE active=1";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            System.err.println("[DB] part2件数取得エラー: " + e.getMessage());
        }
        return 0;
    }

    public Part2TemplateRecord getNextPart2Template(String accountName) {
        String normalized = normalizeAccountName(accountName);
        ensureTemplateState(normalized);
        int nextIndex = getNextPart2Index(normalized);
        Part2TemplateRecord next = findPart2TemplateAtOrAfter(nextIndex);
        if (next != null) return next;
        return findPart2TemplateAtOrAfter(1);
    }

    public void advancePart2Rotation(String accountName, int usedTemplateIndex) {
        String normalized = normalizeAccountName(accountName);
        Part2TemplateRecord next = findPart2TemplateAfter(usedTemplateIndex);
        if (next == null) next = findPart2TemplateAtOrAfter(1);
        if (next == null) return;
        setNextPart2Index(normalized, next.templateIndex());
    }

    public void resetPart2Rotation(String accountName) {
        setNextPart2Index(normalizeAccountName(accountName), 1);
    }

    public Integer getLastGreetingId(String accountName) {
        String normalized = normalizeAccountName(accountName);
        ensureAccountPostState(normalized);
        String sql = "SELECT last_greeting_id FROM account_post_state WHERE account_name=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalized);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    int id = rs.getInt(1);
                    return rs.wasNull() ? null : id;
                }
            }
        } catch (SQLException e) {
            System.err.println("[DB] last_greeting_id 取得エラー: " + e.getMessage());
        }
        return null;
    }

    public void setLastGreetingId(String accountName, Integer greetingId) {
        String normalized = normalizeAccountName(accountName);
        ensureAccountPostState(normalized);
        String sql = """
                UPDATE account_post_state
                SET last_greeting_id=?, updated_at=datetime('now','localtime')
                WHERE account_name=?
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (greetingId == null) {
                ps.setNull(1, Types.INTEGER);
            } else {
                ps.setInt(1, greetingId);
            }
            ps.setString(2, normalized);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] last_greeting_id 更新エラー: " + e.getMessage());
        }
    }

    private void ensureAccountPostState(String accountName) {
        String sql = "INSERT OR IGNORE INTO account_post_state(account_name) VALUES(?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountName);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] account_post_state 初期化エラー: " + e.getMessage());
        }
    }

    private void ensureTemplateState(String accountName) {
        String sql = "INSERT OR IGNORE INTO account_template_state(account_name, next_part2_index) VALUES(?, 1)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountName);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] テンプレート状態初期化エラー: " + e.getMessage());
        }
    }

    private int getNextPart2Index(String accountName) {
        String sql = "SELECT next_part2_index FROM account_template_state WHERE account_name=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return Math.max(1, rs.getInt(1));
            }
        } catch (SQLException e) {
            System.err.println("[DB] テンプレート位置取得エラー: " + e.getMessage());
        }
        return 1;
    }

    private void setNextPart2Index(String accountName, int nextIndex) {
        ensureTemplateState(accountName);
        String sql = """
                UPDATE account_template_state
                SET next_part2_index=?, updated_at=datetime('now','localtime')
                WHERE account_name=?
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, Math.max(1, nextIndex));
            ps.setString(2, accountName);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] テンプレート位置更新エラー: " + e.getMessage());
        }
    }

    private Part2TemplateRecord findPart2TemplateAtOrAfter(int templateIndex) {
        String sql = """
                SELECT template_index, content
                FROM part2_templates
                WHERE active=1 AND template_index>=?
                ORDER BY template_index
                LIMIT 1
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, templateIndex);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Part2TemplateRecord(rs.getInt(1), rs.getString(2));
            }
        } catch (SQLException e) {
            System.err.println("[DB] part2取得エラー: " + e.getMessage());
        }
        return null;
    }

    private Part2TemplateRecord findPart2TemplateAfter(int templateIndex) {
        String sql = """
                SELECT template_index, content
                FROM part2_templates
                WHERE active=1 AND template_index>?
                ORDER BY template_index
                LIMIT 1
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, templateIndex);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new Part2TemplateRecord(rs.getInt(1), rs.getString(2));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 次part2取得エラー: " + e.getMessage());
        }
        return null;
    }

    public boolean addGreeting(String text) {
        String sql = "INSERT INTO greetings(text) VALUES(?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, text);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] 挨拶文登録エラー: " + e.getMessage());
            return false;
        }
    }

    public int addGreetings(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return 0;
        }
        String sql = "INSERT INTO greetings(text) VALUES(?)";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            conn.setAutoCommit(false);
            int inserted = 0;
            for (String text : texts) {
                ps.setString(1, text);
                ps.addBatch();
            }
            int[] results = ps.executeBatch();
            for (int result : results) {
                if (result > 0 || result == Statement.SUCCESS_NO_INFO) {
                    inserted++;
                }
            }
            conn.commit();
            return inserted;
        } catch (SQLException e) {
            System.err.println("[DB] 挨拶文一括登録エラー: " + e.getMessage());
            return 0;
        }
    }

    public List<GreetingRecord> getGreetings() {
        String sql = "SELECT id, text FROM greetings ORDER BY id";
        List<GreetingRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new GreetingRecord(rs.getInt(1), rs.getString(2)));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 挨拶文一覧取得エラー: " + e.getMessage());
        }
        return list;
    }

    public int deleteAllGreetings() {
        try (Connection conn = connect(); Statement stmt = conn.createStatement()) {
            conn.setAutoCommit(false);
            int deleted = stmt.executeUpdate("DELETE FROM greetings");
            stmt.executeUpdate("UPDATE account_post_state SET last_greeting_id=NULL, updated_at=datetime('now','localtime')");
            conn.commit();
            return deleted;
        } catch (SQLException e) {
            System.err.println("[DB] 挨拶文全削除エラー: " + e.getMessage());
            return -1;
        }
    }

    public boolean removeGreetingByListNumber(int listNumber) {
        List<GreetingRecord> greetings = getGreetings();
        if (listNumber < 1 || listNumber > greetings.size()) return false;
        int id = greetings.get(listNumber - 1).id();
        String sql = "DELETE FROM greetings WHERE id=?";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] 挨拶文削除エラー: " + e.getMessage());
            return false;
        }
    }

    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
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
    public long saveScheduledTweet(String scheduleId, long chatId, String content, String scheduledTime,
                                   LocalDateTime targetAt,
                                   ConversationSession.BatchContentMode contentMode,
                                   int deleteAfterMinutes) {
        String sql = """
                INSERT INTO scheduled_tweets
                    (schedule_id, chat_id, tweet_content, scheduled_time, target_at, delete_after_minutes, content_mode)
                VALUES (?,?,?,?,?,?,?)
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scheduleId);
            ps.setLong(2, chatId);
            ps.setString(3, content);
            ps.setString(4, scheduledTime);
            ps.setString(5, targetAt != null ? targetAt.toString() : null);
            ps.setInt(6, Math.max(0, deleteAfterMinutes));
            ps.setString(7, contentMode != null ? contentMode.name() : ConversationSession.BatchContentMode.MANUAL.name());
            ps.executeUpdate();
            try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SELECT last_insert_rowid()")) {
                if (rs.next()) return rs.getLong(1);
            }
        } catch (SQLException e) {
            System.err.println("[DB] 予約保存エラー: " + e.getMessage());
        }
        return -1L;
    }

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

    /** 指定チャットで直近に投稿済み（または削除済み）になった予約ツイートを返す */
    public void markScheduledPosted(long scheduledTweetId, String postedUrl) {
        String sql = "UPDATE scheduled_tweets SET status='posted', posted_url=? WHERE id=? AND status='pending'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, postedUrl);
            ps.setLong(2, scheduledTweetId);
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 予約投稿済み更新エラー: " + e.getMessage());
        }
    }

    public boolean cancelScheduledTweet(long scheduledTweetId) {
        String sql = "UPDATE scheduled_tweets SET status='cancelled' WHERE id=? AND status='pending'";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, scheduledTweetId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            System.err.println("[DB] 予約キャンセルエラー: " + e.getMessage());
            return false;
        }
    }

    public int cancelUnrestorablePendingScheduled() {
        String sql = "UPDATE scheduled_tweets SET status='cancelled' WHERE status='pending' AND (target_at IS NULL OR target_at='')";
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            return ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] 復元不能予約キャンセルエラー: " + e.getMessage());
            return 0;
        }
    }

    public List<PendingScheduledRecord> getRestorablePendingScheduled() {
        String sql = """
                SELECT id, schedule_id, chat_id, tweet_content, scheduled_time,
                       target_at, delete_after_minutes, content_mode, created_at
                FROM scheduled_tweets
                WHERE status='pending'
                  AND target_at IS NOT NULL
                  AND target_at!=''
                ORDER BY target_at, id
                """;
        List<PendingScheduledRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new PendingScheduledRecord(
                        rs.getLong("id"),
                        rs.getString("schedule_id"),
                        rs.getLong("chat_id"),
                        rs.getString("tweet_content"),
                        rs.getString("scheduled_time"),
                        rs.getString("target_at"),
                        rs.getInt("delete_after_minutes"),
                        rs.getString("content_mode"),
                        rs.getString("created_at")));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 復元対象予約取得エラー: " + e.getMessage());
        }
        return list;
    }

    public PreviousScheduledTweetRecord getLastCompletedScheduledTweet(long chatId) {
        String sql = """
                SELECT s.posted_url, s.scheduled_time, s.status, t.posted_at
                FROM scheduled_tweets s
                LEFT JOIN tweets t ON t.tweet_url = s.posted_url
                WHERE s.chat_id=?
                  AND s.posted_url IS NOT NULL
                  AND s.status IN ('posted', 'deleted')
                ORDER BY s.id DESC
                LIMIT 1
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new PreviousScheduledTweetRecord(
                            rs.getString("posted_url"),
                            rs.getString("scheduled_time"),
                            rs.getString("posted_at"),
                            rs.getString("status"));
                }
            }
        } catch (SQLException e) {
            System.err.println("[DB] 前回予約投稿取得エラー: " + e.getMessage());
        }
        return null;
    }

    public List<ScheduledPostedTweetRecord> getTodayPostedScheduledTweets(long chatId, String accountName) {
        return getPostedScheduledTweetsOnDate(chatId, accountName, LocalDate.now());
    }

    public List<ScheduledPostedTweetRecord> getPostedScheduledTweetsOnDate(long chatId, String accountName,
                                                                           LocalDate targetDate) {
        String normalizedAccount = normalizeAccountName(accountName);
        String xPattern = "%x.com/" + normalizedAccount + "/status/%";
        String twitterPattern = "%twitter.com/" + normalizedAccount + "/status/%";
        String dateText = targetDate != null ? targetDate.toString() : LocalDate.now().toString();
        String sql = """
                SELECT
                    MIN(s.id) AS id,
                    s.posted_url,
                    MIN(s.scheduled_time) AS scheduled_time,
                    MIN(t.posted_at) AS posted_at,
                    MIN(s.target_at) AS target_at,
                    MIN(s.created_at) AS created_at
                FROM scheduled_tweets s
                LEFT JOIN tweets t ON t.tweet_url = s.posted_url
                WHERE s.chat_id=?
                  AND s.status='posted'
                  AND s.posted_url IS NOT NULL
                  AND s.posted_url!=''
                  AND substr(COALESCE(t.posted_at, replace(s.target_at,'T',' '), s.created_at), 1, 10)
                        = ?
                  AND (?='' OR s.posted_url LIKE ? OR s.posted_url LIKE ?)
                GROUP BY s.posted_url
                ORDER BY COALESCE(MIN(t.posted_at), replace(MIN(s.target_at),'T',' '), MIN(s.created_at)), MIN(s.id)
                """;
        List<ScheduledPostedTweetRecord> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, dateText);
            ps.setString(3, normalizedAccount);
            ps.setString(4, xPattern);
            ps.setString(5, twitterPattern);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new ScheduledPostedTweetRecord(
                            rs.getLong("id"),
                            rs.getString("posted_url"),
                            rs.getString("scheduled_time"),
                            rs.getString("posted_at"),
                            rs.getString("target_at"),
                            rs.getString("created_at")));
                }
            }
        } catch (SQLException e) {
            System.err.println("[DB] 予約投稿済み取得エラー (" + dateText + "): " + e.getMessage());
        }
        return list;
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
                    COUNT(CASE WHEN status='pending'
                                  AND target_at IS NOT NULL
                                  AND target_at!=''
                                  AND target_at > ?
                               THEN 1 END),
                    COUNT(CASE WHEN status='deleted'   THEN 1 END),
                    MIN(CASE WHEN status='pending'
                               AND target_at IS NOT NULL
                               AND target_at!=''
                               AND target_at > ?
                             THEN scheduled_time END)
                FROM scheduled_tweets
                WHERE chat_id=? AND date(created_at)=date('now','localtime')
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            String now = LocalDateTime.now().toString();
            ps.setString(1, now);
            ps.setString(2, now);
            ps.setLong(3, chatId);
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
                WHERE chat_id=?
                  AND status='pending'
                  AND target_at IS NOT NULL
                  AND target_at!=''
                  AND target_at > ?
                ORDER BY target_at
                LIMIT 30
                """;
        List<PendingItem> list = new ArrayList<>();
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, LocalDateTime.now().toString());
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                list.add(new PendingItem(rs.getString(1), rs.getString(2)));
            }
        } catch (SQLException e) {
            System.err.println("[DB] 予約一覧取得エラー: " + e.getMessage());
        }
        return list;
    }

    /** 今日の予約件数（pending + posted）を返す（日次上限チェック用） */
    public int getTodayTotalScheduled(long chatId) {
        String sql = """
                SELECT COUNT(*)
                FROM scheduled_tweets
                WHERE chat_id=?
                  AND date(created_at)=date('now','localtime')
                  AND status!='cancelled'
                  AND (
                    status!='pending'
                    OR (
                      target_at IS NOT NULL
                      AND target_at!=''
                      AND target_at > ?
                    )
                  )
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, LocalDateTime.now().toString());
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

    public void saveSchedulePreference(long chatId, String accountName, int intervalMinutes,
                                       int deleteAfterMinutes,
                                       ConversationSession.BatchContentMode contentMode) {
        String sql = """
                INSERT OR REPLACE INTO schedule_preferences
                    (chat_id, account_name, interval_minutes, delete_after_minutes, content_mode, updated_at)
                VALUES (?,?,?,?,?,datetime('now','localtime'))
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, normalizeAccountName(accountName));
            ps.setInt(3, Math.max(0, intervalMinutes));
            ps.setInt(4, Math.max(0, deleteAfterMinutes));
            ps.setString(5, contentMode != null
                    ? contentMode.name()
                    : ConversationSession.BatchContentMode.MANUAL.name());
            ps.executeUpdate();
        } catch (SQLException e) {
            System.err.println("[DB] schedule_preferences 保存エラー: " + e.getMessage());
        }
    }

    public SchedulePreference getSchedulePreference(long chatId, String accountName) {
        String sql = """
                SELECT interval_minutes, delete_after_minutes, content_mode, updated_at
                FROM schedule_preferences
                WHERE chat_id=? AND account_name=?
                """;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, chatId);
            ps.setString(2, normalizeAccountName(accountName));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    ConversationSession.BatchContentMode mode = ConversationSession.BatchContentMode.MANUAL;
                    try {
                        mode = ConversationSession.BatchContentMode.valueOf(rs.getString("content_mode"));
                    } catch (Exception ignored) {
                        // 古い/不正な値は手入力扱いにする
                    }
                    return new SchedulePreference(
                            Math.max(0, rs.getInt("interval_minutes")),
                            Math.max(0, rs.getInt("delete_after_minutes")),
                            mode,
                            rs.getString("updated_at"));
                }
            }
        } catch (SQLException e) {
            System.err.println("[DB] schedule_preferences 取得エラー: " + e.getMessage());
        }
        return null;
    }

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

    public record AccountRecord(String name, String profilePath, boolean current) {}
    public record TemplateSyncResult(int activeTotal, int inserted, int updated, int deactivated) {}
    public record Part2TemplateRecord(int templateIndex, String content) {}
    public record GreetingRecord(int id, String text) {}
    private record TemplateRow(String content, String contentHash, boolean active) {}

    public record TweetRecord(String url, String text, String postedAt, String status) {
        @Override
        public String toString() {
            String icon = "active".equals(status) ? "✅" : "🗑";
            String shortText = text.length() > 30 ? text.substring(0, 30) + "..." : text;
            return icon + " " + postedAt + "\n" + shortText + "\n" + url;
        }
    }

    public record ScheduleStatus(int posted, int pending, int deleted, String nextTime) {}

    public record PreviousScheduledTweetRecord(String url, String scheduledTime, String postedAt, String status) {}

    public record ScheduledPostedTweetRecord(long id, String url, String scheduledTime,
                                             String postedAt, String targetAt, String createdAt) {}

    public record SchedulePreference(int intervalMinutes, int deleteAfterMinutes,
                                     ConversationSession.BatchContentMode contentMode,
                                     String updatedAt) {}

    public record PendingScheduledRecord(long id, String scheduleId, long chatId, String content,
                                          String scheduledTime, String targetAt,
                                          int deleteAfterMinutes, String contentMode,
                                         String createdAt) {}

    public record PendingItem(String scheduledTime, String content) {
        public String shortContent() {
            String c = content.replaceAll("[\u200B\u200C\u200D\uFEFF]", ""); // 不可視文字除去
            return c.length() > 20 ? c.substring(0, 20) + "..." : c;
        }
    }
}
