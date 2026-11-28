use crate::overlay::{self, Tone};
use crate::realtime::{self, Event};
use crate::supabase::{RemoteDeviceEvent, RemoteFocusSession, Supabase};
use crate::tracker::Tracker;
use crate::{enforce, hosts, notify, project, usage};
use anyhow::Result;
use chrono::{SubsecRound, Utc};
use serde_json::json;
use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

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
    fn wait_sample(&mut self, sb: &Supabase, enabled: bool) -> bool {
        let interval = Duration::from_secs(SAMPLE_SECS as u64);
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
                if let Ok(Some(session)) = sb.get_active_session() {
                    if remote_stop_requested(
                        session.active,
                        same_start(session.started_at.as_deref(), &self.started),
                        &mut self.observed_active,
                    ) {
                        println!("Focus session ended from another device — stopping.");
                        return true;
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
    let allowed: Vec<String> = cfg.allowed_apps.iter().map(|s| s.to_lowercase()).collect();
    let blocked: Vec<String> = cfg.blocked_apps.iter().map(|s| s.to_lowercase()).collect();
    let quit: Vec<String> = cfg
        .force_quit_apps
        .iter()
        .map(|s| s.to_lowercase())
        .collect();

    hosts::clear(); // remove any stale block first
    while overlay::take_countdown_action().is_some() {}
    let started = Utc::now().trunc_subsecs(3);
    let shared_start = cfg
        .remote_start
        .clone()
        .unwrap_or_else(|| started.to_rfc3339());
    control::start(shared_start.clone(), cfg.strict);
    let _session_guard = SessionGuard; // clears the block + HUD on any exit (incl. panic)
    let sites_blocked = cfg.block_sites && !cfg.blocked_sites.is_empty();
    // The hosts block doesn't reach a tab that's already open (live connections, the
    // browser's own DNS cache), so also act on the browser window's title.
    let site_words = site_keywords(&cfg.blocked_sites);
    if sites_blocked {
        if let Err(e) = hosts::apply(&cfg.blocked_sites) {
            eprintln!("site block: {e}");
        }
    }

    let broadcast_active = (cfg.broadcast || publish_status)
        && sb
            .set_active_session(&started.to_rfc3339(), device_id, broadcast_config(cfg))
            .is_ok();
    on_started();

    overlay::set_session(
        cfg.label.as_deref().unwrap_or("Focus"),
        (cfg.cycles * cfg.focus_min + (cfg.cycles - 1).max(0) * cfg.break_min) * 60,
    );
    let title = if let Some(threshold) = cfg.auto_threshold_min {
        format!("In the zone for {threshold} min \u{2014} focus started")
    } else if cfg.source.as_deref() == Some("AUTO") {
        format!(
            "Auto-focus started \u{b7} {} \u{b7} {} min",
            cfg.label.as_deref().unwrap_or("Focus"),
            cfg.focus_min
        )
    } else {
        "Focus session started".to_string()
    };
    let mut body = if cfg.auto_threshold_min.is_some() {
        format!(
            "{} · {} min · end anytime from the tray",
            cfg.label.as_deref().unwrap_or("Focus"),
            cfg.focus_min
        )
    } else {
        [
            sites_blocked.then_some("Sites blocked"),
            (cfg.broadcast && broadcast_active).then_some("phone locked"),
        ]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join(" · ")
    };
    if cfg.broadcast && !broadcast_active {
        body.push_str(" · phone not reached (offline)");
    }
    overlay::banner(&title, &body, Tone::Good);
    let mut last_block_notice: HashMap<String, Instant> = HashMap::new();
    let mut off_secs = 0i64; // total off-task seconds, for the live HUD

    let mut tracker = Tracker::new();
    let mut active_secs = 0i64;
    let mut violations = 0i64;
    let mut by_app: HashMap<String, i64> = HashMap::new(); // productive seconds per app
    let mut off_app: HashMap<String, i64> = HashMap::new();
    let mut seen: HashSet<String> = HashSet::new(); // apps already reported this run
    let mut ran_full_time = true;
    let mut remote = RemoteStop {
        last_check: Instant::now(),
        observed_active: broadcast_active || cfg.source.as_deref() != Some("AUTO"),
        deferred: Vec::new(),
        local_end: false,
        started: shared_start.clone(),
    };
    let mut last_usage_flush = Instant::now();

    'session: for cycle in 1..=cfg.cycles {
        println!(
            "[cycle {}/{}] Focus {}m — stay in your allowed apps.",
            cycle, cfg.cycles, cfg.focus_min
        );
        let block_secs = cfg.focus_min * 60;
        overlay::phase(true, cycle, cfg.cycles, block_secs);
        if cycle > 1 {
            overlay::banner(
                &format!("Back to focus · cycle {}/{}", cycle, cfg.cycles),
                &format!("{}m of focus — stay on task.", cfg.focus_min),
                Tone::Good,
            );
        }
        let mut elapsed = 0i64;
        let mut win_active = 0i64;
        let mut win_idle = 0i64;
        while elapsed < block_secs {
            if remote.wait_sample(sb, cfg.watch_remote_stop) {
                let remaining = (block_secs - elapsed)
                    + (cfg.cycles - cycle) * (cfg.focus_min + cfg.break_min) * 60;
                ran_full_time = !remote.local_end && finished_with_other_device(remaining);
                break 'session;
            }
            elapsed += SAMPLE_SECS;
            let active = tracker.sample_active();
            let engaged = tracker.engaged();
            let window = tracker.active_window_info();
            let display_name = window.display_name();
            let (app, pid) = (window.app, window.pid);
            // Quota time counts the app being open (idle cutoff); session scoring below
            // still uses real input activity.
            if engaged {
                let project = project::parse_project(&app, &window.title);
                usage::record(&app, project.as_deref(), SAMPLE_SECS);
            }
            if last_usage_flush.elapsed() >= Duration::from_secs(60) {
                usage::flush(sb, device_id);
                last_usage_flush = Instant::now();
            }
            if !app.is_empty() && seen.insert(app.clone()) {
                let _ = sb.upsert_device_app(device_id, &app, &display_name);
            }
            let blocked_site = if sites_blocked && is_browser(&app) {
                blocked_site_in_title(&window.title, &site_words)
            } else {
                None
            };
            if quit.iter().any(|a| app.contains(a)) {
                enforce::force_quit(pid);
                block_notice(&mut last_block_notice, &app, "Force-quit");
            } else if blocked.iter().any(|a| app.contains(a)) {
                enforce::minimize_foreground();
                block_notice(&mut last_block_notice, &app, "Minimized");
            } else if let Some(site) = &blocked_site {
                enforce::minimize_foreground();
                block_notice(&mut last_block_notice, site, "Minimized");
            }
            // A blocked site is off-task even inside an allowed browser.
            let on_task = blocked_site.is_none() && allowed.iter().any(|a| app.contains(a));
            if active {
                win_active += SAMPLE_SECS;
            } else {
                win_idle += SAMPLE_SECS;
            }
            if active && on_task {
                active_secs += SAMPLE_SECS;
                *by_app.entry(app.clone()).or_default() += SAMPLE_SECS;
            } else if active {
                violations += 1;
                off_secs += SAMPLE_SECS;
                *off_app.entry(app.clone()).or_default() += SAMPLE_SECS;
            }
            overlay::stats(active_secs, off_secs);
            if win_active + win_idle >= 60 {
                let _ = sb.insert_device_event(&RemoteDeviceEvent {
                    device_id: device_id.to_string(),
                    session_id: None,
                    kind: "INPUT_ACTIVITY".into(),
                    occurred_at: Utc::now().to_rfc3339(),
                    payload: json!({ "activeSeconds": win_active, "idleSeconds": win_idle, "app": app }),
                });
                win_active = 0;
                win_idle = 0;
            }
        }
        if cycle < cfg.cycles && cfg.break_min > 0 {
            println!("[cycle {}/{}] Break {}m.", cycle, cfg.cycles, cfg.break_min);
            overlay::phase(false, cycle, cfg.cycles, cfg.break_min * 60);
            overlay::banner(
                &format!("Break · {}m", cfg.break_min),
                "Look away from the screen and stretch.",
                Tone::Warn,
            );
            for tick in 0..(cfg.break_min * 60 / SAMPLE_SECS) {
                if remote.wait_sample(sb, cfg.watch_remote_stop) {
                    let remaining = cfg.break_min * 60 - tick * SAMPLE_SECS
                        + (cfg.cycles - cycle) * cfg.focus_min * 60
                        + (cfg.cycles - cycle - 1) * cfg.break_min * 60;
                    ran_full_time = !remote.local_end && finished_with_other_device(remaining);
                    break 'session;
                }
                tracker.sample_active();
                let window = tracker.active_window_info();
                if tracker.engaged() {
                    let project = project::parse_project(&window.app, &window.title);
                    usage::record(&window.app, project.as_deref(), SAMPLE_SECS);
                }
                if last_usage_flush.elapsed() >= Duration::from_secs(60) {
                    usage::flush(sb, device_id);
                    last_usage_flush = Instant::now();
                }
            }
        }
    }

    control::finish();
    hosts::clear();
    overlay::clear_hud();
    if cfg.broadcast || publish_status || (remote.local_end && cfg.watch_remote_stop) {
        let _ = sb.clear_active_session(
            &shared_start,
            (cfg.remote_start.is_none()).then_some(device_id),
        );
    }

    usage::flush(sb, device_id);
    let ended = Utc::now();
    let focused_min = active_secs / 60;
    let planned = cfg.cycles * cfg.focus_min;
    let outcome = session_outcome(ran_full_time, active_secs, planned * 60);

    let sync_result = sb.insert_focus_session(&RemoteFocusSession {
        id: uuid::Uuid::new_v4().to_string(),
        device_id: device_id.to_string(),
        started_at: started.to_rfc3339(),
        ended_at: ended.to_rfc3339(),
        planned_focus_min: planned,
        focused_min,
        active_min: focused_min,
        cycles: cfg.cycles,
        violations,
        strict: cfg.strict,
        outcome: outcome.into(),
        config: json!({ "allowed": cfg.allowed_apps, "apps": by_app, "offTask": off_app }),
    });

    let off_task_min = off_app.values().sum::<i64>() / 60;
    let title = final_title(ran_full_time, outcome);
    let summary = if ran_full_time && outcome != "COMPLETED" {
        format!("{focused_min} min on-task · need at least 20% of {planned} min")
    } else {
        format!("{focused_min} min productive · {off_task_min} min off-task")
    };
    overlay::clear_hud();
    overlay::banner(
        title,
        &summary,
        if outcome == "COMPLETED" {
            Tone::Good
        } else {
            Tone::Warn
        },
    );
    notify::toast(title, &summary); // keeps a record in the Action Center

    println!(
        "Session complete: {}/{} focus min productive · {} off-task switches. Synced.",
        focused_min, planned, violations
    );
    sync_result
}

#[cfg(test)]
mod tests;
