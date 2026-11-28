use crate::overlay::{self, Tone};
use crate::realtime::{self, Event};
use crate::supabase::{RemoteDeviceEvent, Supabase};
use crate::tracker::Tracker;
use crate::{enforce, hosts, notify, project, usage};
use anyhow::Result;
use chrono::{SubsecRound, Utc};
use serde_json::json;
use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub struct SessionConfig {
    pub strict: bool,
    pub remote_start: Option<String>,
    pub focus_min: i64,
    pub break_min: i64,
    pub cycles: i64,
    pub allowed_apps: Vec<String>,
    pub blocked_apps: Vec<String>,
    pub force_quit_apps: Vec<String>,
    pub blocked_sites: Vec<String>,
    pub block_sites: bool, // per-session gate: only null-route sites when the session asked for it
    pub watch_remote_stop: bool, // abort if the shared active_sessions row is cleared (e.g. phone ended it)
    pub broadcast: bool,         // upsert active_sessions so other devices start too
    pub label: Option<String>,
    pub source: Option<String>,
    pub auto_threshold_min: Option<i64>,
}

mod control;
mod resume;
pub(crate) use resume::{rebuild, recover, ResumeState};
mod outbox;
pub(crate) use outbox::retry as retry_outbox;
mod runner;
pub(crate) use runner::run_resumed;
pub(crate) mod ownership;
pub use control::{is_running, request_end, session_id, strict_session};

const SAMPLE_SECS: i64 = 5;
const REMOTE_CHECK_SECS: i64 = 15; // how often to re-check the shared active_sessions row
const BLOCK_NOTICE_COOLDOWN_SECS: u64 = 60; // don't re-announce the same blocked app more often than this
const MIN_PRODUCTIVE_FRACTION: f64 = 0.2;

/// Shared session metadata, including auto-focus attribution when supplied.
fn broadcast_config(cfg: &SessionConfig) -> serde_json::Value {
    let mut config = json!({
        "focusBlockMin": cfg.focus_min, "breakMin": cfg.break_min,
        "cycles": cfg.cycles, "blockSites": cfg.block_sites,
        "blockPhone": cfg.broadcast, "strict": cfg.strict,
    });
    if let Some(label) = &cfg.label {
        config["label"] = json!(label);
    }
    if let Some(source) = &cfg.source {
        config["source"] = json!(source);
    }
    config
}

const BROWSERS: [&str; 8] = [
    "chrome", "edge", "firefox", "brave", "opera", "vivaldi", "arc", "safari",
];
/// Labels that don't identify a site ("m.youtube.com", "bbc.co.uk").
const GENERIC_LABELS: [&str; 8] = ["www", "m", "com", "co", "org", "net", "app", "web"];

fn is_browser(app: &str) -> bool {
    BROWSERS.iter().any(|b| app.contains(b))
}

/// "youtube.com" / "https://m.youtube.com/feed" → "youtube": the word a browser shows in
/// the tab title. Very short names are skipped (too likely to match unrelated titles).
fn site_keywords(sites: &[String]) -> Vec<String> {
    let mut words: Vec<String> = sites
        .iter()
        .filter_map(|site| {
            let host = site.trim().to_lowercase();
            let host = host.split("://").last()?.split('/').next()?.to_string();
            let labels: Vec<&str> = host.split('.').collect();
            let name_labels = &labels[..labels.len().saturating_sub(1)];
            name_labels
                .iter()
                .filter(|l| !GENERIC_LABELS.contains(l))
                .max_by_key(|l| l.len())
                .filter(|l| l.len() >= 4)
                .map(|l| l.to_string())
        })
        .collect();
    words.sort();
    words.dedup();
    words
}

/// The blocked site shown in a browser window title, matched as a whole word
/// ("(645) YouTube - Google Chrome" → "youtube"; "youtubers notes" doesn't match).
fn blocked_site_in_title(title: &str, keywords: &[String]) -> Option<String> {
    let title = title.to_lowercase();
    let words: Vec<&str> = title.split(|c: char| !c.is_alphanumeric()).collect();
    keywords
        .iter()
        .find(|k| words.contains(&k.as_str()))
        .cloned()
}

/// The other device (same start time) can finish a few seconds before us and clear
/// the shared row; a stop that close to the end is a completed session, not an early one.
fn finished_with_other_device(remaining_secs: i64) -> bool {
    remaining_secs <= NATURAL_END_SLACK_SECS
}

const NATURAL_END_SLACK_SECS: i64 = 120;
fn same_start(remote: Option<&str>, local: &str) -> bool {
    remote
        .and_then(|s| chrono::DateTime::parse_from_rfc3339(s).ok())
        .zip(chrono::DateTime::parse_from_rfc3339(local).ok())
        .is_some_and(|(a, b)| a == b)
}

/// A local-only auto session must not stop on a stale inactive shared row.
fn remote_stop_requested(active: bool, same_start: bool, observed_active: &mut bool) -> bool {
    if !same_start {
        return false;
    }
    if active {
        *observed_active = true;
        false
    } else {
        *observed_active
    }
}

/// Interrupt a sample wait for remote stops without advancing session time.
/// Other invalidations are held until the watch loop resumes.
struct RemoteStop {
    last_check: Instant,
    observed_active: bool,
    deferred: Vec<Event>,
    local_end: bool,
    started: String,
}

impl RemoteStop {
    fn wait_sample(&mut self, sb: &Supabase, enabled: bool, interval: Duration) -> bool {
        let started = Instant::now();
        loop {
            if control::end_requested() {
                self.local_end = true;
                return true;
            }
            let timeout = interval.saturating_sub(started.elapsed()).min(
                Duration::from_secs(REMOTE_CHECK_SECS as u64)
                    .saturating_sub(self.last_check.elapsed()),
            );
            let events = realtime::wait(timeout);
            let changed = events.contains(&Event::ActiveSession);
            for event in events {
                if event != Event::ActiveSession
                    && event != Event::EndFocus
                    && !self.deferred.contains(&event)
                {
                    self.deferred.push(event);
                }
            }
            if enabled
                && (changed
                    || self.last_check.elapsed() >= Duration::from_secs(REMOTE_CHECK_SECS as u64))
            {
                self.last_check = Instant::now();
                if let Ok(row) = sb.get_active_session() {
                    if self.observed_active
                        && runner::resumed_remote_ended(row.as_ref(), &self.started)
                    {
                        crate::log_line("Focus session ended from another device");
                        return true;
                    }
                    if let Some(session) = row {
                        if remote_stop_requested(
                            session.active,
                            same_start(session.started_at.as_deref(), &self.started),
                            &mut self.observed_active,
                        ) {
                            return true;
                        }
                    }
                }
            }
            if !enabled {
                self.last_check = Instant::now();
            }
            if started.elapsed() >= interval {
                return false;
            }
        }
    }
}

impl Drop for RemoteStop {
    fn drop(&mut self) {
        // Reconcile the shared row and anything changed while this session ran.
        realtime::publish(self.deferred.drain(..).chain([Event::ActiveSession]));
    }
}

/// A full session must include a minimum amount of productive focus time.
fn session_outcome(
    ran_full_time: bool,
    productive_secs: i64,
    planned_focus_secs: i64,
) -> &'static str {
    let enough = planned_focus_secs <= 0
        || productive_secs >= (planned_focus_secs as f64 * MIN_PRODUCTIVE_FRACTION).ceil() as i64;
    if ran_full_time && enough {
        "COMPLETED"
    } else {
        "ENDED_EARLY"
    }
}

fn final_title(ran_full_time: bool, outcome: &str) -> &'static str {
    if outcome == "COMPLETED" {
        "Focus session complete"
    } else if !ran_full_time {
        "Focus session ended early"
    } else {
        "Session over — not enough on-task time to count"
    }
}

/// Whether the blocked-app announcement cooldown has elapsed.
fn should_announce(last: Option<Instant>, now: Instant) -> bool {
    last.is_none_or(|t| now.duration_since(t).as_secs() >= BLOCK_NOTICE_COOLDOWN_SECS)
}

/// Clears the hosts-file site block and hides the on-screen timer when dropped,
/// so an early return or a panic never leaves sites null-routed or a stale HUD.
struct SessionGuard;
impl Drop for SessionGuard {
    fn drop(&mut self) {
        control::finish();
        hosts::clear();
        overlay::clear_hud();
    }
}

/// Announce that an app was blocked, at most once per app per cooldown (avoids
/// spam while a blocked app stays in the foreground).
fn block_notice(last: &mut HashMap<String, Instant>, app: &str, action: &str) {
    let now = Instant::now();
    if should_announce(last.get(app).copied(), now) {
        last.insert(app.to_string(), now);
        overlay::banner(
            &format!("{action}: {app}"),
            "Blocked during focus",
            Tone::Bad,
        );
    }
}

/// Runs a focus session, measuring productive time (input activity while an allowed
/// app is focused) and writing telemetry + a final session row to Supabase.
pub fn run_session(sb: &Supabase, device_id: &str, cfg: &SessionConfig) -> Result<()> {
    run_session_started(sb, device_id, cfg, false, || {})
}
pub fn run_session_started(
    sb: &Supabase,
    device_id: &str,
    cfg: &SessionConfig,
    publish_status: bool,
    on_started: impl FnOnce(),
) -> Result<()> {
    match recover(sb, device_id) {
        Ok(Some(state)) => {
            let previous = state.config.clone();
            let publish = state.publish_status;
            if runner::run_resumed(sb, device_id, &previous, publish, state)? {
                return Ok(());
            }
        }
        Ok(None) => {}
        Err(e) => {
            crate::log_line(&format!("session recovery before start: {e:#}"));
            return Err(e);
        }
    }
    runner::run_inner(sb, device_id, cfg, publish_status, on_started, None)
}

#[cfg(test)]
mod tests;
