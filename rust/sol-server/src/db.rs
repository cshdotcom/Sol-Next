//! SQLite WAL connection pool (`r2d2_sqlite`) and idempotent schema migrations.
//!
//! 100% backward-compatible with existing live `/var/lib/sol-auth-cloud/auth.sqlite3` rows
//! while adding:
//! - `users.argon2_hash` for transparent PBKDF2 -> Argon2id upgrade
//! - `sessions.expires_at_ms` for bounded session TTL enforcement
//! - `plaza_plugins.owner_uid` for strict plugin ownership protection
//! - `bridge_rooms` and `bridge_messages` for persistent monotonic E2EE relay

use r2d2::{CustomizeConnection, Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::{Connection, TransactionBehavior};
use std::collections::HashSet;
use std::path::Path;
use thiserror::Error;

pub type DbPool = Pool<SqliteConnectionManager>;
pub type DbConn = PooledConnection<SqliteConnectionManager>;

#[derive(Debug, Error)]
pub enum DbError {
    #[error("failed to create database directory: {0}")]
    Io(#[from] std::io::Error),
    #[error("sqlite pool error: {0}")]
    Pool(#[from] r2d2::Error),
    #[error("sqlite error: {0}")]
    Sqlite(#[from] rusqlite::Error),
    #[error("bridge mode requires an existing writable login database")]
    BridgeDatabaseRequired,
    #[error("bridge mode requires a compatible users and sessions schema")]
    BridgeSchemaRequired,
    #[error("bridge mode requires a complete model service configuration")]
    BridgeConfigRequired,
}

/// Applies busy_timeout (FIRST), synchronous, foreign_keys, and memory-cache pragmas
/// once when each connection is created by the r2d2 pool.
/// (`PRAGMA journal_mode=WAL` is set once in `run_migrations`.)
#[derive(Debug, Clone, Copy)]
struct SqlitePragmaCustomizer;

impl CustomizeConnection<Connection, rusqlite::Error> for SqlitePragmaCustomizer {
    fn on_acquire(&self, conn: &mut Connection) -> Result<(), rusqlite::Error> {
        conn.execute_batch(
            "PRAGMA busy_timeout=5000;
             PRAGMA synchronous=NORMAL;
             PRAGMA foreign_keys=ON;
             PRAGMA temp_store=MEMORY;
             PRAGMA cache_size=-16384;
             PRAGMA mmap_size=67108864;",
        )
    }
}

/// Opens (or creates) the SQLite WAL pool at `db_path` and runs idempotent migrations.
pub fn init_pool(db_path: &Path) -> Result<DbPool, DbError> {
    if let Some(parent) = db_path.parent()
        && !parent.as_os_str().is_empty()
    {
        std::fs::create_dir_all(parent)?;
    }

    let manager = SqliteConnectionManager::file(db_path);
    let pool = Pool::builder()
        .max_size(16)
        .min_idle(Some(2))
        .connection_customizer(Box::new(SqlitePragmaCustomizer))
        .build(manager)?;

    {
        let mut conn = pool.get()?;
        run_migrations(&mut conn)?;
    }

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if db_path.is_file() {
            let _ = std::fs::set_permissions(db_path, std::fs::Permissions::from_mode(0o600));
        }
    }

    Ok(pool)
}

/// Open the shared login database without CREATE, URI options, migrations,
/// journal-mode changes or chmod. The flags apply to every replacement
/// connection in the pool, even if the file disappears after startup.
pub(crate) fn init_bridge_pool(path: &Path) -> Result<DbPool, DbError> {
    if !path.is_file() {
        return Err(DbError::BridgeDatabaseRequired);
    }
    let manager = SqliteConnectionManager::file(path).with_flags(
        rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    );
    let pool = Pool::builder()
        .min_idle(Some(1))
        .max_size(8)
        .connection_timeout(std::time::Duration::from_secs(5))
        .connection_customizer(Box::new(SqlitePragmaCustomizer))
        .build(manager)?;
    {
        let mut conn = pool.get()?;
        if conn.is_readonly(rusqlite::DatabaseName::Main)? {
            return Err(DbError::BridgeDatabaseRequired);
        }
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        // Check column names without loading any credentials or account rows.
        // Keep in sync with auth::UserRow and resolve_active_session_sync.
        let tables: i64 = tx.query_row(
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('users','sessions')",
            [],
            |row| row.get(0),
        )?;
        if tables != 2 || tx.prepare(
            "SELECT u.uid,u.created_at_ms,u.identifier,u.identifier_type,u.provider,
                    u.display_name,u.phone_masked,u.email,u.password_salt,u.password_hash,
                    u.pbkdf2_iters,u.argon2_hash,u.plan,u.entitlements_json,u.oauth_provider,u.oauth_subject,
                    s.token_hash,s.uid,s.revoked,s.created_at_ms,s.last_seen_ms,s.expires_at_ms
             FROM users u JOIN sessions s ON s.uid=u.uid LIMIT 0",
        ).is_err() {
            return Err(DbError::BridgeSchemaRequired);
        }
        crate::model_service::init(&tx)?;
        tx.commit()?;
    }
    Ok(pool)
}

/// Checks live database connectivity using `SELECT 1`.
pub fn health_check(pool: &DbPool) -> Result<(), DbError> {
    let conn = pool.get()?;
    let val: i64 = conn.query_row("SELECT 1", [], |row| row.get(0))?;
    if val != 1 {
        return Err(DbError::Sqlite(rusqlite::Error::InvalidQuery));
    }
    Ok(())
}

fn table_columns(conn: &Connection, table: &str) -> Result<HashSet<String>, rusqlite::Error> {
    let pragma = format!("PRAGMA table_info({table})");
    let mut stmt = conn.prepare(&pragma)?;
    let rows = stmt.query_map([], |r| r.get::<_, String>(1))?;
    let mut cols = HashSet::new();
    for col in rows {
        cols.insert(col?);
    }
    Ok(cols)
}

/// Runs idempotent startup migrations compatible with existing live `auth.sqlite3`.
pub fn run_migrations(conn: &mut Connection) -> Result<(), rusqlite::Error> {
    conn.execute_batch(
        "PRAGMA busy_timeout=5000;
         PRAGMA journal_mode=WAL;
         PRAGMA synchronous=NORMAL;
         PRAGMA foreign_keys=ON;",
    )?;

    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;

    tx.execute_batch(
        r#"
        CREATE TABLE IF NOT EXISTS users (
            uid TEXT PRIMARY KEY,
            identifier TEXT UNIQUE NOT NULL,
            identifier_type TEXT NOT NULL,
            provider TEXT NOT NULL,
            display_name TEXT NOT NULL,
            phone_masked TEXT NOT NULL DEFAULT '',
            email TEXT NOT NULL DEFAULT '',
            password_salt BLOB,
            password_hash BLOB,
            plan TEXT NOT NULL DEFAULT 'free_deepseek',
            entitlements_json TEXT NOT NULL DEFAULT '["deepseek-flash"]',
            pbkdf2_iters INTEGER NOT NULL DEFAULT 120000,
            oauth_provider TEXT NOT NULL DEFAULT '',
            oauth_subject TEXT NOT NULL DEFAULT '',
            argon2_hash TEXT NOT NULL DEFAULT '',
            created_at_ms INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS sessions (
            token_hash TEXT PRIMARY KEY,
            uid TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            last_seen_ms INTEGER NOT NULL,
            device_hint TEXT NOT NULL DEFAULT '',
            revoked INTEGER NOT NULL DEFAULT 0,
            expires_at_ms INTEGER NOT NULL DEFAULT 0,
            FOREIGN KEY (uid) REFERENCES users(uid) ON DELETE CASCADE
        );
        CREATE INDEX IF NOT EXISTS idx_sessions_uid ON sessions(uid);

        CREATE TABLE IF NOT EXISTS login_failures (
            identifier TEXT PRIMARY KEY,
            count INTEGER NOT NULL DEFAULT 0,
            locked_until_ms INTEGER NOT NULL DEFAULT 0,
            updated_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS oauth_states (
            server_state TEXT PRIMARY KEY,
            client_state TEXT NOT NULL DEFAULT '',
            provider TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            expires_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS plaza_plugins (
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            tagline TEXT NOT NULL,
            description TEXT DEFAULT '',
            version TEXT DEFAULT '1.0.0',
            author_name TEXT DEFAULT 'Sol Community',
            author_handle TEXT DEFAULT '@sol_dev',
            category TEXT DEFAULT 'productivity',
            kind TEXT DEFAULT 'skill_pack',
            icon_emoji TEXT DEFAULT '🧩',
            brand_id TEXT DEFAULT '',
            repo_url TEXT DEFAULT '',
            mcp_endpoint_url TEXT DEFAULT '',
            permissions_json TEXT DEFAULT '[]',
            slash_commands_json TEXT DEFAULT '[]',
            system_prompt_rule TEXT DEFAULT '',
            quick_actions_json TEXT DEFAULT '[]',
            downloads INTEGER DEFAULT 1,
            stars INTEGER DEFAULT 1,
            verified INTEGER DEFAULT 0,
            owner_uid TEXT NOT NULL DEFAULT '',
            created_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS social_posts (
            id TEXT PRIMARY KEY,
            author_uid TEXT NOT NULL,
            author_name TEXT NOT NULL,
            author_handle TEXT NOT NULL,
            author_bio TEXT DEFAULT '',
            author_verified INTEGER DEFAULT 0,
            author_badge TEXT DEFAULT '',
            content TEXT NOT NULL,
            tags_json TEXT DEFAULT '[]',
            plugin_card_json TEXT DEFAULT '',
            parent_post_id TEXT DEFAULT '',
            like_count INTEGER DEFAULT 0,
            repost_count INTEGER DEFAULT 0,
            reply_count INTEGER DEFAULT 0,
            created_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS social_likes (
            post_id TEXT NOT NULL,
            uid TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY (post_id, uid)
        );

        CREATE TABLE IF NOT EXISTS social_reposts (
            post_id TEXT NOT NULL,
            uid TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY (post_id, uid)
        );

        CREATE TABLE IF NOT EXISTS social_follows (
            follower_uid TEXT NOT NULL,
            target_uid TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY (follower_uid, target_uid)
        );

        CREATE TABLE IF NOT EXISTS social_bump_friends (
            uid_a TEXT NOT NULL,
            uid_b TEXT NOT NULL,
            via TEXT DEFAULT 'bump',
            met_at_ms INTEGER NOT NULL,
            PRIMARY KEY (uid_a, uid_b)
        );

        CREATE TABLE IF NOT EXISTS social_reports (
            id TEXT PRIMARY KEY,
            post_id TEXT NOT NULL,
            reporter_uid TEXT NOT NULL,
            reason TEXT DEFAULT '',
            created_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS bridge_rooms (
            room_id TEXT PRIMARY KEY,
            room_auth_hash TEXT NOT NULL,
            boot_id TEXT NOT NULL,
            next_seq INTEGER NOT NULL,
            updated_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS bridge_messages (
            room_id TEXT NOT NULL,
            seq INTEGER NOT NULL,
            dir TEXT NOT NULL,
            envelope_json TEXT NOT NULL,
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY (room_id, seq)
        );

        CREATE TABLE IF NOT EXISTS country_daily_metrics (
            day_utc TEXT NOT NULL,
            country_code TEXT NOT NULL,
            event_type TEXT NOT NULL,
            count INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(day_utc, country_code, event_type)
        );

        CREATE TABLE IF NOT EXISTS email_otp_codes (
            email TEXT PRIMARY KEY,
            code_hash TEXT NOT NULL,
            salt TEXT NOT NULL,
            expires_at_ms INTEGER NOT NULL,
            attempts INTEGER NOT NULL DEFAULT 0,
            sent_at_ms INTEGER NOT NULL
        );
        "#,
    )?;

    // Idempotent ALTER TABLE upgrades for existing legacy auth.sqlite3 databases
    let user_cols = table_columns(&tx, "users")?;
    if !user_cols.contains("pbkdf2_iters") {
        tx.execute(
            "ALTER TABLE users ADD COLUMN pbkdf2_iters INTEGER NOT NULL DEFAULT 120000",
            [],
        )?;
    }
    if !user_cols.contains("oauth_provider") {
        tx.execute(
            "ALTER TABLE users ADD COLUMN oauth_provider TEXT NOT NULL DEFAULT ''",
            [],
        )?;
    }
    if !user_cols.contains("oauth_subject") {
        tx.execute(
            "ALTER TABLE users ADD COLUMN oauth_subject TEXT NOT NULL DEFAULT ''",
            [],
        )?;
    }
    if !user_cols.contains("argon2_hash") {
        tx.execute(
            "ALTER TABLE users ADD COLUMN argon2_hash TEXT NOT NULL DEFAULT ''",
            [],
        )?;
    }

    let session_cols = table_columns(&tx, "sessions")?;
    if !session_cols.contains("expires_at_ms") {
        tx.execute(
            "ALTER TABLE sessions ADD COLUMN expires_at_ms INTEGER NOT NULL DEFAULT 0",
            [],
        )?;
    }

    let plugin_cols = table_columns(&tx, "plaza_plugins")?;
    if !plugin_cols.contains("owner_uid") {
        tx.execute(
            "ALTER TABLE plaza_plugins ADD COLUMN owner_uid TEXT NOT NULL DEFAULT ''",
            [],
        )?;
    }

    tx.execute_batch(
        r#"
        CREATE INDEX IF NOT EXISTS idx_users_oauth ON users(oauth_provider, oauth_subject);
        CREATE INDEX IF NOT EXISTS idx_sessions_expires ON sessions(expires_at_ms);
        CREATE INDEX IF NOT EXISTS idx_login_failures_updated ON login_failures(updated_at_ms);
        CREATE INDEX IF NOT EXISTS idx_social_posts_parent_created ON social_posts(parent_post_id, created_at_ms DESC);
        CREATE INDEX IF NOT EXISTS idx_social_posts_author_created ON social_posts(author_uid, created_at_ms DESC);
        CREATE INDEX IF NOT EXISTS idx_social_likes_uid ON social_likes(uid, post_id);
        CREATE INDEX IF NOT EXISTS idx_social_reposts_uid ON social_reposts(uid, post_id);
        CREATE INDEX IF NOT EXISTS idx_social_reports_post_reporter ON social_reports(post_id, reporter_uid);
        CREATE INDEX IF NOT EXISTS idx_bridge_rooms_updated ON bridge_rooms(updated_at_ms);
        CREATE INDEX IF NOT EXISTS idx_bridge_messages_room_dir_seq ON bridge_messages(room_id, dir, seq);
        CREATE INDEX IF NOT EXISTS idx_bridge_messages_created ON bridge_messages(created_at_ms);
        CREATE INDEX IF NOT EXISTS idx_country_daily_metrics_day ON country_daily_metrics(day_utc);
        CREATE INDEX IF NOT EXISTS idx_email_otp_codes_expires ON email_otp_codes(expires_at_ms);
        "#,
    )?;

    tx.commit()?;
    Ok(())
}

/// Current Unix epoch time in milliseconds.
pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Converts a Unix epoch timestamp in milliseconds to a UTC `YYYY-MM-DD` day string.
pub fn utc_day_string(epoch_ms: i64) -> String {
    let secs = epoch_ms.div_euclid(1000);
    let days = secs.div_euclid(86_400);
    // Howard Hinnant's civil_from_days algorithm (days since 1970-01-01)
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if m <= 2 { y + 1 } else { y };
    format!("{year:04}-{m:02}-{d:02}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bridge_does_not_create_a_login_database_or_its_directory() {
        let folder = std::env::temp_dir().join(format!("bridge-missing-{}", uuid::Uuid::new_v4()));
        let path = folder.join("login.sqlite");
        assert!(matches!(
            init_bridge_pool(&path),
            Err(DbError::BridgeDatabaseRequired)
        ));
        assert!(!folder.exists());
        let path = folder.with_extension("sqlite");
        assert!(matches!(
            init_bridge_pool(&path),
            Err(DbError::BridgeDatabaseRequired)
        ));
        assert!(!path.exists());
    }

    #[test]
    fn bridge_checks_login_schema_and_installs_only_model_objects() {
        let path =
            std::env::temp_dir().join(format!("bridge-test-{}.sqlite", uuid::Uuid::new_v4()));
        let conn = Connection::open(&path).unwrap();
        conn.execute_batch("CREATE TABLE users(uid TEXT PRIMARY KEY)")
            .unwrap();
        assert!(matches!(
            init_bridge_pool(&path),
            Err(DbError::BridgeSchemaRequired)
        ));
        let count = |sql: &str| conn.query_row(sql, [], |r| r.get::<_, i64>(0)).unwrap();
        assert_eq!(
            count("SELECT count(*) FROM sqlite_master WHERE type='table'"),
            1
        );
        conn.execute_batch(
            "DROP TABLE users;
             CREATE TABLE users(uid TEXT PRIMARY KEY,created_at_ms,identifier,identifier_type,
                 provider,display_name,phone_masked,email,password_salt,password_hash,pbkdf2_iters,
                 argon2_hash,plan,entitlements_json,oauth_provider,oauth_subject);
             CREATE TABLE sessions(token_hash TEXT PRIMARY KEY,uid,revoked,created_at_ms,last_seen_ms,expires_at_ms);
             INSERT INTO users(uid) VALUES('test-user');"
        ).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o640)).unwrap();
        }
        let pool = init_bridge_pool(&path).unwrap();
        assert_eq!(
            count("SELECT count(*) FROM sqlite_master WHERE type='table'"),
            6
        );
        assert_eq!(
            count("SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'model_%'"),
            4
        );
        assert_eq!(
            count(
                "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'model_external_%'"
            ),
            3
        );
        assert_eq!(
            count(
                "SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name='model_revoke_on_delete'"
            ),
            1
        );
        assert_eq!(count("SELECT count(*) FROM users"), 1);
        assert_eq!(
            conn.query_row("PRAGMA journal_mode", [], |r| r.get::<_, String>(0))
                .unwrap(),
            "delete"
        );
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o640
            );
        }
        drop(pool);
        drop(conn);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn utc_day_string_handles_epoch_and_leap_day() {
        assert_eq!(utc_day_string(0), "1970-01-01");
        // 2024-02-29T12:00:00Z = 1709208000000 ms
        assert_eq!(utc_day_string(1_709_208_000_000), "2024-02-29");
        // 2026-12-04T00:00:00Z = 1796342400000 ms
        assert_eq!(utc_day_string(1_796_342_400_000), "2026-12-04");
    }
}
