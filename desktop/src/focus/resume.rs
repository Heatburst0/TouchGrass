//! Resume snapshots are validated for consistency, not authenticated against local
//! administrators. A coherent edit, deletion, or a plausible forward clock change
//! while the agent is off cannot be distinguished from real downtime offline.
//! Live progression uses capped monotonic samples; backwards/over-one-day gaps
//! preserve the checkpoint's remaining time. A hard kill during a disk failure can
//! still lose the latest checkpoint or an outbox entry retained only in memory.
use super::{session_outcome, SessionConfig};
use crate::{
    config::Config,
    supabase::{RemoteFocusSession, Supabase},
};
use anyhow::{bail, Context, Result};
use chrono::{DateTime, Duration, Utc};
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, fs, io::Write};

#[derive(Serialize, Deserialize)]
pub(crate) struct Phase {
    pub focus: bool,
    pub cycle: i64,
    pub end: DateTime<Utc>,
}

#[derive(Serialize, Deserialize)]
pub(crate) struct ResumeState {
    version: u32,
    #[serde(skip)]
    pub armed: bool,
    #[serde(skip)]
    pub guard_device: Option<String>,
    /// Set once the owner was compared against a signed-in account.
    #[serde(skip)]
    owner_checked: bool,
    pub config: SessionConfig,
    pub started_at: String,
    pub planned_end: DateTime<Utc>,
    pub phases: Vec<Phase>,
    pub record_id: String,
    pub user_id: Option<String>,
    #[serde(default)]
    pub last_checkpoint_utc: Option<DateTime<Utc>>,
    #[serde(default)]
    pub remaining_secs: Option<i64>,
    pub productive_secs: i64,
    pub off_task_secs: i64,
    pub violations: i64,
    pub by_app: HashMap<String, i64>,
    pub off_app: HashMap<String, i64>,
    pub publish_status: bool,
    pub observed_active: bool,
    pub terminal: Option<RemoteFocusSession>,
    recorded: bool,
    pub clear_shared: bool,
}

impl ResumeState {
    pub fn new(
        cfg: &SessionConfig,
        started_at: String,
        user_id: Option<String>,
        publish_status: bool,
    ) -> Result<Self> {
        if !(1..=1440).contains(&cfg.focus_min)
            || !(0..=1440).contains(&cfg.break_min)
            || !(1..=100).contains(&cfg.cycles)
        {
            bail!("invalid session durations");
        }
        let mut end = DateTime::parse_from_rfc3339(&started_at)?.with_timezone(&Utc);
        let mut phases = Vec::new();
        for cycle in 1..=cfg.cycles {
            end = end
                .checked_add_signed(
                    Duration::try_minutes(cfg.focus_min).context("invalid focus duration")?,
                )
                .context("focus deadline out of range")?;
            phases.push(Phase {
                focus: true,
                cycle,
                end,
            });
            if cycle < cfg.cycles && cfg.break_min > 0 {
                end = end
                    .checked_add_signed(
                        Duration::try_minutes(cfg.break_min).context("invalid break duration")?,
                    )
                    .context("break deadline out of range")?;
                phases.push(Phase {
                    focus: false,
                    cycle,
                    end,
                });
            }
        }
        Ok(Self {
            version: 1,
            armed: false,
            guard_device: None,
            owner_checked: false,
            config: cfg.clone(),
            started_at,
            planned_end: end,
            phases,
            record_id: uuid::Uuid::new_v4().to_string(),
            user_id,
            last_checkpoint_utc: None,
            remaining_secs: None,
            productive_secs: 0,
            off_task_secs: 0,
            violations: 0,
            by_app: HashMap::new(),
            off_app: HashMap::new(),
            publish_status,
            observed_active: cfg.source.as_deref() != Some("AUTO"),
            terminal: None,
            recorded: false,
            clear_shared: false,
        })
    }

    pub fn remaining(&self, now: DateTime<Utc>) -> i64 {
        (self.planned_end - now).num_seconds().max(0)
    }

    pub fn save(&self) {
        if let Err(e) = atomic_write("session.json", self) {
            crate::log_line(&format!("session checkpoint failed: {e:#}"));
        }
    }

    pub fn resume_remaining(&self, now: DateTime<Utc>) -> i64 {
        let saved = self.remaining_secs.unwrap_or_else(|| self.remaining(now));
        match self.last_checkpoint_utc {
            Some(checkpoint) => remaining_after_gap(saved, (now - checkpoint).num_seconds()),
            None => self.remaining(now),
        }
    }

    pub fn checkpoint(&mut self, remaining: i64) {
        self.last_checkpoint_utc = Some(Utc::now());
        self.remaining_secs = Some(remaining);
        self.save();
    }

    pub fn end_early(&mut self, device: &str, reason: &str) {
        let mut record = self.record(device, false, Utc::now());
        record.config["reason"] = serde_json::json!(reason);
        self.terminal = Some(record);
    }

    pub fn record(&self, device: &str, full: bool, ended: DateTime<Utc>) -> RemoteFocusSession {
        let cfg = &self.config;
        RemoteFocusSession {
            id: self.record_id.clone(),
            device_id: device.into(),
            started_at: self.started_at.clone(),
            ended_at: ended.to_rfc3339(),
            planned_focus_min: cfg.cycles * cfg.focus_min,
            focused_min: self.productive_secs / 60,
            active_min: self.productive_secs / 60,
            cycles: cfg.cycles,
            violations: self.violations,
            strict: cfg.strict,
            outcome: session_outcome(full, self.productive_secs, cfg.cycles * cfg.focus_min * 60)
                .into(),
            config: serde_json::json!({"allowed": cfg.allowed_apps, "apps": self.by_app, "offTask": self.off_app}),
        }
    }

    pub fn settle(&mut self, _sb: &Supabase) -> Result<()> {
        super::outbox::enqueue(self)?;
        remove()
    }

    /// A snapshot resumed before sign-in skipped the account check; run it once a
    /// token exists. Another account's session ends quietly and is never recorded.
    pub fn retire_if_other_user(&mut self, sb: &Supabase) -> Result<bool> {
        if self.owner_checked {
            return Ok(false);
        }
        let Ok(user) = sb.current_user_id() else {
            return Ok(false);
        };
        self.owner_checked = true;
        match self.user_id.as_deref() {
            Some(owner) if owner != user => {}
            Some(_) => return Ok(false),
            None => {
                self.user_id = Some(user);
                return Ok(false);
            }
        }
        // Disarm before any fallible operation: this account must never record it.
        self.armed = false;
        crate::log_line("Ending resumed enforcement: session belongs to another account");
        remove()?;
        Ok(true)
    }
}

/// Gaps beyond a day are ambiguous; preserve time instead of crediting them.
pub(super) fn remaining_after_gap(saved: i64, gap: i64) -> i64 {
    if !(0..=24 * 60 * 60).contains(&gap) {
        saved
    } else {
        (saved - gap).max(0)
    }
}

pub(super) fn atomic_write<T: Serialize>(name: &str, value: &T) -> Result<()> {
    let path = Config::dir()?.join(name);
    fs::create_dir_all(path.parent().context("missing parent")?)?;
    let temp = path.with_extension("json.tmp");
    let mut file = fs::File::create(&temp)?;
    file.write_all(&serde_json::to_vec(value)?)?;
    file.sync_all()?;
    drop(file);
    for attempt in 0..5 {
        match fs::rename(&temp, &path) {
            Ok(()) => return Ok(()),
            Err(e) if attempt == 4 => return Err(e).context("replace saved state"),
            Err(_) => std::thread::sleep(std::time::Duration::from_millis(50)),
        }
    }
    Ok(())
}

impl Drop for ResumeState {
    fn drop(&mut self) {
        if self.armed && self.terminal.is_none() {
            let device = self.guard_device.clone();
            if let Some(device) = device {
                self.end_early(&device, "agent error");
                self.clear_shared = self.config.broadcast || self.publish_status;
                // If removal is denied, the surviving file must still look terminal.
                self.save();
                match super::outbox::enqueue(self) {
                    Ok(()) => {
                        if let Err(e) = remove() {
                            crate::log_line(&format!("retire live snapshot: {e}"));
                        }
                    }
                    Err(e) => {
                        self.save();
                        crate::log_line(&format!("error outbox: {e:#}"));
                    }
                }
            }
        }
    }
}

fn decode(text: &str, user: Option<&str>) -> Result<ResumeState> {
    let state: ResumeState = serde_json::from_str(text)?;
    let cfg = &state.config;
    if state.version != 1 || (user.is_some() && state.user_id.as_deref() != user) {
        bail!("unsupported or other-account session file");
    }
    // Recompute the plan to reject corrupt times/configurations before enforcing rules.
    if !(1..=1440).contains(&cfg.focus_min)
        || !(0..=1440).contains(&cfg.break_min)
        || !(1..=100).contains(&cfg.cycles)
        || uuid::Uuid::parse_str(&state.record_id).is_err()
        || state.productive_secs < 0
        || state.off_task_secs < 0
        || state.violations < 0
    {
        bail!("invalid session configuration or counters");
    }
    let expected = ResumeState::new(cfg, state.started_at.clone(), None, false)?;
    if expected.planned_end != state.planned_end
        || expected.phases.len() != state.phases.len()
        || expected
            .phases
            .iter()
            .zip(&state.phases)
            .any(|(a, b)| a.end != b.end || a.focus != b.focus || a.cycle != b.cycle)
    {
        bail!("corrupt session phase plan");
    }
    let total = (state.planned_end
        - DateTime::parse_from_rfc3339(&state.started_at)?.with_timezone(&Utc))
    .num_seconds();
    if state.remaining_secs.is_some_and(|r| r < 0 || r > total)
        || state
            .productive_secs
            .checked_add(state.off_task_secs)
            .is_none_or(|sum| sum > total)
        || state
            .by_app
            .values()
            .chain(state.off_app.values())
            .any(|n| *n < 0 || *n > total)
        || state.last_checkpoint_utc.is_some() != state.remaining_secs.is_some()
    {
        bail!("invalid checkpoint counters");
    }
    if state.recorded && state.terminal.is_none() {
        bail!("recorded session has no final record");
    }
    if state
        .terminal
        .as_ref()
        .is_some_and(|r| r.id != state.record_id || r.started_at != state.started_at)
    {
        bail!("final record does not belong to session");
    }
    Ok(state)
}

pub(super) fn remove() -> Result<()> {
    match fs::remove_file(Config::dir()?.join("session.json")) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.into()),
    }
}

pub(crate) fn recover(sb: &Supabase, device: &str) -> Result<Option<ResumeState>> {
    let path = Config::dir()?.join("session.json");
    let text = read_snapshot(
        || fs::read_to_string(&path),
        || std::thread::sleep(std::time::Duration::from_millis(100)),
    )?;
    let Some(text) = text else {
        return Ok(None);
    };
    match decode(&text, sb.current_user_id().ok().as_deref()) {
        Ok(mut state) => {
            if state.terminal.is_some() {
                state.settle(sb)?;
                return Ok(None);
            }
            Ok(Some(state))
        }
        Err(e) => {
            crate::log_line(&format!("quarantining corrupt session.json: {e:#}"));
            fs::rename(&path, path.with_extension("json.corrupt"))?;
            rebuild(sb, device)
        }
    }
}

/// Only a successfully read snapshot is eligible for decode/quarantine.
fn read_snapshot(
    mut read: impl FnMut() -> std::io::Result<String>,
    mut pause: impl FnMut(),
) -> std::io::Result<Option<String>> {
    let mut attempt = 1;
    loop {
        match read() {
            Ok(text) => return Ok(Some(text)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) if attempt >= 5 => return Err(e),
            Err(_) => pause(),
        }
        attempt += 1;
    }
}

fn rebuild_allowed(
    row: &crate::supabase::ActiveSession,
    device: &str,
    pending: &std::collections::HashSet<String>,
    now: DateTime<Utc>,
) -> bool {
    row.is_live(now)
        && !pending
            .iter()
            .any(|start| super::same_start(row.started_at.as_deref(), start))
        && (row.origin_device_id.as_deref() == Some(device)
            || row
                .config
                .get("strict")
                .and_then(serde_json::Value::as_bool)
                == Some(true))
}

fn unexpired_rebuild(state: ResumeState, now: DateTime<Utc>) -> Option<ResumeState> {
    (state.remaining(now) > 0).then_some(state)
}

pub(crate) fn rebuild(sb: &Supabase, device: &str) -> Result<Option<ResumeState>> {
    if let Err(e) = super::outbox::retry(sb) {
        crate::log_line(&format!("outbox retry before rebuild: {e:#}"));
    }
    let pending = super::outbox::pending_starts()?;
    if let Some(row) = sb.get_active_session()? {
        let now = Utc::now();
        if rebuild_allowed(&row, device, &pending, now) {
            let policy = crate::resolve_policy(sb, &Config::load()?);
            let mut cfg = crate::schedule::session_from_config(&row.config, &policy);
            cfg.remote_start.clone_from(&row.started_at);
            return Ok(unexpired_rebuild(
                ResumeState::new(
                    &cfg,
                    row.started_at.context("missing start")?,
                    Some(sb.current_user_id()?),
                    false,
                )?,
                now,
            ));
        }
    }
    Ok(None)
}

#[cfg(test)]
mod tests;
