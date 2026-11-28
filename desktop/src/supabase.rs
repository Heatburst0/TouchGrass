use anyhow::{anyhow, Context, Result};
use chrono::{DateTime, Duration, NaiveDate, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

/// Minimal blocking Supabase client: GoTrue auth (email OTP) + PostgREST writes.
#[derive(Clone)]
pub struct Supabase {
    http: reqwest::blocking::Client,
    url: String,
    anon_key: String,
    access_token: std::sync::Arc<std::sync::Mutex<Option<String>>>,
}

#[derive(Debug, Deserialize)]
pub struct Session {
    pub access_token: String,
    pub refresh_token: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct RemoteFocusSession {
    pub id: String,
    pub device_id: String,
    pub started_at: String, // RFC3339
    pub ended_at: String,   // RFC3339
    pub planned_focus_min: i64,
    pub focused_min: i64,
    pub active_min: i64,
    pub cycles: i64,
    pub violations: i64,
    pub strict: bool,
    pub outcome: String,
    pub config: Value,
}

#[derive(Debug, Serialize)]
pub struct RemoteDeviceEvent {
    pub device_id: String,
    pub session_id: Option<String>,
    pub kind: String,
    pub occurred_at: String, // RFC3339
    pub payload: Value,
}

#[derive(Debug, Deserialize)]
#[allow(dead_code)] // wire model: some columns are decoded but not all are read yet
pub struct RemoteSchedule {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub recurrence: Value,
    #[serde(default)]
    pub start_local_time: String,
    #[serde(default)]
    pub timezone: String,
    #[serde(default)]
    pub focus_block_min: i64,
    #[serde(default)]
    pub break_min: i64,
    #[serde(default)]
    pub cycles: i64,
    #[serde(default)]
    pub target_platforms: Vec<String>,
    #[serde(default)]
    pub enabled: bool,
}

impl Supabase {
    pub fn new(url: &str, anon_key: &str) -> Self {
        Supabase {
            http: reqwest::blocking::Client::new(),
            url: url.trim_end_matches('/').to_string(),
            anon_key: anon_key.to_string(),
            access_token: Default::default(),
        }
    }

    pub fn set_access(&mut self, token: String) {
        *self.access_token.lock().unwrap_or_else(|e| e.into_inner()) = Some(token);
    }

    // ---- auth (email OTP: no browser redirect) ----

    pub fn send_otp(&self, email: &str) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}/auth/v1/otp", self.url))
            .header("apikey", &self.anon_key)
            .json(&json!({ "email": email, "create_user": true }))
            .send()?;
        expect_ok(resp, "send OTP")
    }

    pub fn verify_otp(&self, email: &str, token: &str) -> Result<Session> {
        let resp = self
            .http
            .post(format!("{}/auth/v1/verify", self.url))
            .header("apikey", &self.anon_key)
            .json(&json!({ "type": "email", "email": email, "token": token }))
            .send()?;
        json_ok(resp, "verify OTP")
    }

    /// Verify using the token embedded in the default sign-in link (works without
    /// a custom email template / SMTP).
    pub fn verify_token_hash(&self, token_hash: &str) -> Result<Session> {
        let resp = self
            .http
            .post(format!("{}/auth/v1/verify", self.url))
            .header("apikey", &self.anon_key)
            .json(&json!({ "type": "magiclink", "token_hash": token_hash }))
            .send()?;
        json_ok(resp, "verify link")
    }

    pub fn refresh(&self, refresh_token: &str) -> Result<Session> {
        let resp = self
            .http
            .post(format!(
                "{}/auth/v1/token?grant_type=refresh_token",
                self.url
            ))
            .header("apikey", &self.anon_key)
            .json(&json!({ "refresh_token": refresh_token }))
            .timeout(std::time::Duration::from_secs(5))
            .send()?;
        json_ok(resp, "refresh session")
    }

    // ---- PostgREST ----

    /// The current JWT, also used to authenticate the Realtime channel.
    pub fn access_token(&self) -> Result<String> {
        self.access_token
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
            .context("not authenticated")
    }

    /// Read the authenticated JWT subject without a network dependency on enforcement.
    pub(crate) fn current_user_id(&self) -> Result<String> {
        let token = self.access_token()?;
        let payload = token.split('.').nth(1).context("missing JWT payload")?;
        let mut bytes = Vec::new();
        let (mut buffer, mut bits) = (0u32, 0u32);
        for ch in payload.bytes().take_while(|ch| *ch != b'=') {
            let value = match ch {
                b'A'..=b'Z' => ch - b'A',
                b'a'..=b'z' => ch - b'a' + 26,
                b'0'..=b'9' => ch - b'0' + 52,
                b'-' | b'+' => 62,
                b'_' | b'/' => 63,
                _ => return Err(anyhow!("invalid JWT payload")),
            };
            buffer = (buffer << 6) | u32::from(value);
            bits += 6;
            if bits >= 8 {
                bits -= 8;
                bytes.push((buffer >> bits) as u8);
                buffer &= (1 << bits) - 1;
            }
        }
        let user: Value = serde_json::from_slice(&bytes)?;
        Ok(user
            .get("sub")
            .and_then(Value::as_str)
            .context("missing account id")?
            .into())
    }

    fn access(&self) -> Result<String> {
        self.access_token()
    }

    fn insert<T: Serialize>(&self, table: &str, body: &T) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}/rest/v1/{}", self.url, table))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .header("Content-Type", "application/json")
            .header("Prefer", "resolution=merge-duplicates")
            .json(body)
            .timeout(std::time::Duration::from_secs(5))
            .send()?;
        expect_ok(resp, &format!("insert into {}", table))
    }

    /// Register this laptop and refresh `last_seen_at` — also the heartbeat the phone
    /// reads to show "Laptop agent online".
    pub fn upsert_device(&self, id: &str, name: &str) -> Result<()> {
        self.insert(
            "devices",
            &json!({
                "id": id,
                "platform": "DESKTOP",
                "name": name,
                "last_seen_at": chrono::Utc::now().to_rfc3339(),
            }),
        )
    }

    /// Report an app seen in the foreground so the phone can offer it in the rules
    /// picker. `app_name` is the lowercased match key; `display_name` is for the UI.
    pub fn upsert_device_app(
        &self,
        device_id: &str,
        app_name: &str,
        display_name: &str,
    ) -> Result<()> {
        self.insert(
            "device_apps",
            &json!({
                "device_id": device_id,
                "app_name": app_name,
                "display_name": display_name,
                "last_seen": chrono::Utc::now().to_rfc3339(),
            }),
        )
    }

    /// Only locally parsed folder names belong in this table.
    pub fn upsert_device_project(
        &self,
        device_id: &str,
        app_name: &str,
        project: &str,
    ) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}/rest/v1/device_projects", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .header("Prefer", "resolution=merge-duplicates")
            .timeout(std::time::Duration::from_secs(10))
            .json(&json!({
                "device_id": device_id,
                "app_name": app_name,
                "project": project,
                "last_seen": chrono::Utc::now().to_rfc3339(),
            }))
            .send()?;
        expect_ok(resp, "upsert device project")
    }

    pub fn insert_focus_session(&self, s: &RemoteFocusSession) -> Result<()> {
        // Migration 20260913120000_init.sql declares focus_sessions.id PRIMARY KEY.
        self.insert("focus_sessions?on_conflict=id", s)
    }

    pub fn insert_device_event(&self, e: &RemoteDeviceEvent) -> Result<()> {
        self.insert("device_events", e)
    }

    pub fn write_countdown(&self, device: &str, row: Option<&crate::countdown::Row>) -> Result<()> {
        if let Some(row) = row {
            let resp = self
                .http
                .post(format!("{}/rest/v1/autofocus_countdowns", self.url))
                .header("apikey", &self.anon_key)
                .header("Authorization", format!("Bearer {}", self.access()?))
                .header("Prefer", "resolution=merge-duplicates")
                .json(&{
                    let mut row = row.clone();
                    row.remaining_secs = (row.ends_at - Utc::now()).num_seconds().max(0);
                    row
                })
                .timeout(std::time::Duration::from_secs(10))
                .send()?;
            return expect_ok(resp, "upsert countdown");
        }
        let resp = self
            .http
            .delete(format!("{}/rest/v1/autofocus_countdowns", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .query(&[("device_id", format!("eq.{device}"))])
            .timeout(std::time::Duration::from_secs(10))
            .send()?;
        expect_ok(resp, "delete countdown")
    }

    pub fn adjust_countdown(&self, row: &crate::countdown::Row) -> Result<()> {
        let resp = self
            .http
            .patch(format!("{}/rest/v1/autofocus_countdowns", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .query(&[
                ("device_id", format!("eq.{}", row.device_id)),
                ("updated_at", format!("eq.{}", row.updated_at.to_rfc3339())),
            ])
            .json(&json!({"ends_at": row.ends_at, "remaining_secs": (row.ends_at - Utc::now()).num_seconds().max(0), "alive_at": Utc::now()}))
            .timeout(std::time::Duration::from_secs(10))
            .send()?;
        expect_ok(resp, "adjust countdown")
    }

    pub fn countdown_skip(&self, device: &str) -> Result<Option<crate::countdown::Row>> {
        let resp = self
            .http
            .get(format!("{}/rest/v1/autofocus_countdowns", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .query(&[
                ("device_id", format!("eq.{device}")),
                ("select", "*".into()),
            ])
            .timeout(std::time::Duration::from_secs(10))
            .send()?;
        let rows: Vec<crate::countdown::Row> = json_ok(resp, "read countdown")?;
        Ok(rows.into_iter().next())
    }

    pub fn autofocus_event(
        &self,
        device: &str,
        target: &WorkTarget,
        kind: &str,
        client_id: &str,
    ) -> Result<()> {
        self.http
            .post(format!(
                "{}/rest/v1/autofocus_events?on_conflict=client_id",
                self.url
            ))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .header("Prefer", "resolution=ignore-duplicates")
            .timeout(std::time::Duration::from_secs(20))
            .json(&json!({"device_id": device, "target_id": target.id,
                "label": target.label, "kind": kind, "client_id": client_id}))
            .send()?
            .error_for_status()?;
        Ok(())
    }

    pub fn list_schedules(&self) -> Result<Vec<RemoteSchedule>> {
        let resp = self
            .http
            .get(format!("{}/rest/v1/focus_schedules?select=*", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .send()?;
        json_ok(resp, "list schedules")
    }

    /// Fetch enabled quota/auto-focus targets owned by the signed-in user.
    pub fn list_work_targets(&self) -> Result<Vec<WorkTarget>> {
        let resp = self
            .http
            .get(format!(
                "{}/rest/v1/work_targets?select=*&enabled=eq.true",
                self.url
            ))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .send()?;
        json_ok(resp, "list work targets")
    }

    /// Atomically increment active app/project seconds for a local calendar day.
    pub fn add_app_usage(
        &self,
        device_id: &str,
        day: NaiveDate,
        app: &str,
        project: &str,
        secs: i64,
    ) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}/rest/v1/rpc/add_app_usage", self.url))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .json(&json!({
                "p_device_id": device_id,
                "p_day": day.format("%Y-%m-%d").to_string(),
                "p_app": app,
                "p_project": project,
                "p_seconds": secs,
            }))
            .send()?;
        expect_ok(resp, "add app usage")
    }

    fn get_one<T: for<'de> Deserialize<'de>>(&self, table: &str) -> Result<Option<T>> {
        let resp = self
            .http
            .get(format!("{}/rest/v1/{}?select=*", self.url, table))
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .timeout(std::time::Duration::from_secs(2))
            .send()?;
        let rows: Vec<T> = json_ok(resp, table)?;
        Ok(rows.into_iter().next())
    }

    pub fn get_policy(&self) -> Result<Option<Policy>> {
        self.get_one("focus_policy")
    }

    pub fn upsert_policy(&self, p: &Policy) -> Result<()> {
        self.insert(
            "focus_policy",
            &json!({
                "allowed_apps": p.allowed_apps,
                "blocked_apps": p.blocked_apps,
                "force_quit_apps": p.force_quit_apps,
                "blocked_sites": p.blocked_sites,
            }),
        )
    }

    pub fn get_active_session(&self) -> Result<Option<ActiveSession>> {
        self.get_one("active_sessions")
    }

    pub fn set_active_session(
        &self,
        started_at: &str,
        device_id: &str,
        config: Value,
    ) -> Result<()> {
        self.insert(
            "active_sessions",
            &json!({
                "active": true,
                "started_at": started_at,
                "origin_device_id": device_id,
                "config": config,
            }),
        )
    }

    pub fn clear_active_session(&self, started: &str, origin: Option<&str>) -> Result<()> {
        let request = self
            .http
            .patch(format!("{}/rest/v1/active_sessions", self.url))
            .query(&crate::focus::ownership::clear_filters(started, origin));
        let response = request
            .header("apikey", &self.anon_key)
            .header("Authorization", format!("Bearer {}", self.access()?))
            .json(&json!({"active": false}))
            .send()?;
        expect_ok(response, "clear owned session")
    }
}

#[derive(Debug, Default, Deserialize)]
pub struct Policy {
    #[serde(default)]
    pub allowed_apps: Vec<String>,
    #[serde(default)]
    pub blocked_apps: Vec<String>,
    #[serde(default)]
    pub force_quit_apps: Vec<String>,
    #[serde(default)]
    pub blocked_sites: Vec<String>,
}

/// Work target defaults mirror the database migration, including older payloads.
#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct WorkTarget {
    pub id: String,
    pub label: String,
    pub app_name: String,
    pub project: Option<String>,
    pub auto_focus: bool,
    pub auto_focus_after_min: i64,
    pub focus_min: i64,
    pub block_sites: bool,
    pub block_phone: bool,
    pub enabled: bool,
}

impl Default for WorkTarget {
    fn default() -> Self {
        Self {
            id: String::new(),
            label: String::new(),
            app_name: String::new(),
            project: None,
            auto_focus: false,
            auto_focus_after_min: 3,
            focus_min: 50,
            block_sites: true,
            block_phone: true,
            enabled: true,
        }
    }
}

#[derive(Debug, Deserialize)]
pub struct ActiveSession {
    #[serde(default)]
    pub active: bool,
    #[serde(default)]
    pub started_at: Option<String>,
    #[serde(default)]
    pub origin_device_id: Option<String>,
    #[serde(default)]
    pub config: Value,
}

/// Extra time past the planned end before an uncleared row counts as stale.
const STALE_SLACK_SECS: i64 = 120;

impl ActiveSession {
    /// Running right now: active AND before its planned end. The owner clears the row
    /// when it finishes, but a killed app or failed network write leaves `active=true`
    /// forever — that must not block auto-focus or be joined hours later.
    pub fn is_live(&self, now: DateTime<Utc>) -> bool {
        let Some(started) = self
            .started_at
            .as_deref()
            .and_then(|s| DateTime::parse_from_rfc3339(s).ok())
        else {
            return false;
        };
        let get = |k: &str, d: i64| self.config.get(k).and_then(Value::as_i64).unwrap_or(d);
        let cycles = get("cycles", 1).max(1);
        let planned_min =
            get("focusBlockMin", 25).max(1) * cycles + get("breakMin", 5).max(0) * (cycles - 1);
        let end = started.with_timezone(&Utc)
            + Duration::minutes(planned_min)
            + Duration::seconds(STALE_SLACK_SECS);
        self.active && now < end
    }
}

fn expect_ok(resp: reqwest::blocking::Response, what: &str) -> Result<()> {
    if resp.status().is_success() {
        Ok(())
    } else {
        let code = resp.status();
        Err(anyhow!(
            "{} failed ({}): {}",
            what,
            code,
            resp.text().unwrap_or_default()
        ))
    }
}

fn json_ok<T: for<'de> Deserialize<'de>>(
    resp: reqwest::blocking::Response,
    what: &str,
) -> Result<T> {
    if resp.status().is_success() {
        resp.json::<T>()
            .with_context(|| format!("decode {} response", what))
    } else {
        let code = resp.status();
        Err(anyhow!(
            "{} failed ({}): {}",
            what,
            code,
            resp.text().unwrap_or_default()
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn work_target_missing_fields_use_database_defaults() {
        let target: WorkTarget = serde_json::from_value(json!({})).unwrap();
        assert!(target.id.is_empty() && target.label.is_empty() && target.app_name.is_empty());
        assert!(target.project.is_none());
        assert!(!target.auto_focus);
        assert_eq!((target.auto_focus_after_min, target.focus_min), (3, 50));
        assert!(target.enabled && target.block_sites && target.block_phone);
        let target: WorkTarget = serde_json::from_value(json!({
            "id": "target", "app_name": "code", "label": "Build",
            "project": "TouchGrass", "auto_focus": true, "auto_focus_after_min": 2,
            "focus_min": 25, "block_sites": false, "block_phone": false, "enabled": false,
        }))
        .unwrap();
        assert!(target.auto_focus);
        assert!(!target.enabled && !target.block_sites && !target.block_phone);
        assert_eq!(target.project.as_deref(), Some("TouchGrass"));
        assert_eq!((target.auto_focus_after_min, target.focus_min), (2, 25));
    }

    #[test]
    fn uncleared_session_row_stops_counting_after_its_planned_end() {
        let row: ActiveSession = serde_json::from_value(json!({
            "active": true, "started_at": "2026-11-28T10:00:00.123+00:00",
            "config": {"focusBlockMin": 25, "breakMin": 5, "cycles": 2},
        }))
        .unwrap();
        let at = |s: &str| DateTime::parse_from_rfc3339(s).unwrap().with_timezone(&Utc);
        // 2×25 focus + 1×5 break = 55 min, plus slack.
        assert!(row.is_live(at("2026-11-28T10:56:00Z")));
        assert!(!row.is_live(at("2026-11-28T10:58:00Z")));
        let cleared = ActiveSession {
            active: false,
            ..row
        };
        assert!(!cleared.is_live(at("2026-11-28T10:01:00Z")));
        let no_start: ActiveSession = serde_json::from_value(json!({"active": true})).unwrap();
        assert!(!no_start.is_live(at("2026-11-28T10:01:00Z")));
    }
}
