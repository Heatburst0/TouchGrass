use crate::overlay::{self, Tone};
use crate::realtime::{self, Event};
use crate::supabase::{RemoteDeviceEvent, RemoteFocusSession, Supabase};
use crate::tracker::Tracker;
use crate::{enforce, hosts, notify, project, usage};
use anyhow::Result;
use chrono::Utc;
use serde_json::json;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

pub struct SessionConfig {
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

static RUNNING: AtomicBool = AtomicBool::new(false);
static END_REQUESTED: AtomicBool = AtomicBool::new(false);

pub fn is_running() -> bool {
    RUNNING.load(Ordering::SeqCst)
}

pub fn request_end() {
    if is_running() {
        END_REQUESTED.store(true, Ordering::SeqCst);
        realtime::publish([Event::EndFocus]);
    }
}

const SAMPLE_SECS: i64 = 5;
const REMOTE_CHECK_SECS: i64 = 15; // how often to re-check the shared active_sessions row
const BLOCK_NOTICE_COOLDOWN_SECS: u64 = 60; // don't re-announce the same blocked app more often than this
const MIN_PRODUCTIVE_FRACTION: f64 = 0.2;

/// Shared session metadata, including auto-focus attribution when supplied.
fn broadcast_config(cfg: &SessionConfig) -> serde_json::Value {
    let mut config = json!({
        "focusBlockMin": cfg.focus_min, "breakMin": cfg.break_min,
        "cycles": cfg.cycles, "blockSites": cfg.block_sites,
        "blockPhone": cfg.broadcast,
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

/// A local-only auto session must not stop on a stale inactive shared row.
fn remote_stop_requested(active: bool, observed_active: &mut bool) -> bool {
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
}

impl RemoteStop {
    fn wait_sample(&mut self, sb: &Supabase, enabled: bool) -> bool {
        let interval = Duration::from_secs(SAMPLE_SECS as u64);
        let started = Instant::now();
        loop {
            if END_REQUESTED.swap(false, Ordering::SeqCst) {
                self.local_end = true;
                overlay::banner("Focus session ended early", "", Tone::Warn);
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
                    if remote_stop_requested(session.active, &mut self.observed_active) {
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

/// Whether the blocked-app announcement cooldown has elapsed.
fn should_announce(last: Option<Instant>, now: Instant) -> bool {
    last.is_none_or(|t| now.duration_since(t).as_secs() >= BLOCK_NOTICE_COOLDOWN_SECS)
}

/// Clears the hosts-file site block and hides the on-screen timer when dropped,
/// so an early return or a panic never leaves sites null-routed or a stale HUD.
struct SessionGuard;
impl Drop for SessionGuard {
    fn drop(&mut self) {
        RUNNING.store(false, Ordering::SeqCst);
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
    let allowed: Vec<String> = cfg.allowed_apps.iter().map(|s| s.to_lowercase()).collect();
    let blocked: Vec<String> = cfg.blocked_apps.iter().map(|s| s.to_lowercase()).collect();
    let quit: Vec<String> = cfg
        .force_quit_apps
        .iter()
        .map(|s| s.to_lowercase())
        .collect();

    hosts::clear(); // remove any stale block first
    END_REQUESTED.store(false, Ordering::SeqCst);
    RUNNING.store(true, Ordering::SeqCst);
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

    let started = Utc::now();
    let broadcast_active = cfg.broadcast
        && sb
            .set_active_session(&started.to_rfc3339(), device_id, broadcast_config(cfg))
            .is_ok();

    let title = if let Some(threshold) = cfg.auto_threshold_min {
        format!("In the zone for {threshold} min \u{2014} locking it in \u{1f512}")
    } else if cfg.source.as_deref() == Some("AUTO") {
        format!(
            "Auto-focus started \u{b7} {} \u{b7} {} min",
            cfg.label.as_deref().unwrap_or("Focus"),
            cfg.focus_min
        )
    } else {
        "Focus session started".to_string()
    };
    let body = if cfg.auto_threshold_min.is_some() {
        format!(
            "{} \u{b7} {} min focus",
            cfg.label.as_deref().unwrap_or("Focus"),
            cfg.focus_min
        )
    } else {
        format!(
            "{}×{}m focus{}{}",
            cfg.cycles,
            cfg.focus_min,
            if cfg.break_min > 0 && cfg.cycles > 1 {
                format!(" · {}m breaks", cfg.break_min)
            } else {
                String::new()
            },
            if sites_blocked {
                " · sites blocked"
            } else {
                ""
            }
        )
    };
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

    RUNNING.store(false, Ordering::SeqCst);
    hosts::clear();
    overlay::clear_hud();
    if cfg.broadcast {
        let _ = sb.clear_active_session();
    }

    usage::flush(sb, device_id);
    let ended = Utc::now();
    let focused_min = active_secs / 60;
    let planned = cfg.cycles * cfg.focus_min;
    let outcome = session_outcome(ran_full_time, active_secs, planned * 60);

    sb.insert_focus_session(&RemoteFocusSession {
        id: uuid::Uuid::new_v4().to_string(),
        device_id: device_id.to_string(),
        started_at: started.to_rfc3339(),
        ended_at: ended.to_rfc3339(),
        planned_focus_min: planned,
        focused_min,
        active_min: focused_min,
        cycles: cfg.cycles,
        violations,
        strict: false,
        outcome: outcome.into(),
        config: json!({ "allowed": cfg.allowed_apps, "apps": by_app, "offTask": off_app }),
    })?;

    let off_task_min = off_app.values().sum::<i64>() / 60;
    let title = if outcome == "COMPLETED" {
        "Focus session complete"
    } else {
        "Focus session ended early"
    };
    let summary = format!("{focused_min} min productive · {off_task_min} min off-task");
    overlay::clear_hud();
    overlay::banner(title, &summary, Tone::Good);
    notify::toast(title, &summary); // keeps a record in the Action Center

    println!(
        "Session complete: {}/{} focus min productive · {} off-task switches. Synced.",
        focused_min, planned, violations
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auto_broadcast_preserves_session_options_and_attribution() {
        let cfg = SessionConfig {
            focus_min: 50,
            break_min: 0,
            cycles: 1,
            allowed_apps: vec![],
            blocked_apps: vec![],
            force_quit_apps: vec![],
            blocked_sites: vec![],
            block_sites: true,
            watch_remote_stop: true,
            broadcast: true,
            label: Some("Build TouchGrass".into()),
            source: Some("AUTO".into()),
            auto_threshold_min: None,
        };
        assert_eq!(
            broadcast_config(&cfg),
            json!({
                "focusBlockMin": 50, "breakMin": 0, "cycles": 1,
                "blockSites": true, "blockPhone": true,
                "source": "AUTO", "label": "Build TouchGrass",
            })
        );
    }

    #[test]
    fn local_auto_ignores_stale_inactive_row_until_shared_activity() {
        let mut observed = false;
        assert!(!remote_stop_requested(false, &mut observed));
        assert!(!remote_stop_requested(true, &mut observed));
        assert!(remote_stop_requested(false, &mut observed));
        // Joined and broadcast sessions already know the shared session exists.
        assert!(remote_stop_requested(false, &mut true));
    }

    #[test]
    fn outcome_requires_full_time_and_productivity() {
        assert_eq!(session_outcome(true, 60, 100), "COMPLETED");
        assert_eq!(session_outcome(true, 0, 100), "ENDED_EARLY");
        assert_eq!(session_outcome(true, 20, 100), "COMPLETED");
        assert_eq!(session_outcome(true, 20, 101), "ENDED_EARLY");
        assert_eq!(session_outcome(true, 21, 101), "COMPLETED");
        assert_eq!(session_outcome(false, 100, 100), "ENDED_EARLY");
        assert_eq!(session_outcome(true, 0, 0), "COMPLETED");
        assert_eq!(session_outcome(true, 0, -1), "COMPLETED");
        assert_eq!(session_outcome(false, 0, 0), "ENDED_EARLY");
    }

    #[test]
    fn blocked_sites_are_recognised_in_browser_titles_only_as_whole_words() {
        let words = site_keywords(&[
            "youtube.com".into(),
            "https://m.youtube.com/feed".into(),
            "www.instagram.com".into(),
            "x.com".into(), // too short to match safely
            "bbc.co.uk".into(),
        ]);
        assert_eq!(words, vec!["instagram", "youtube"]);
        assert_eq!(
            blocked_site_in_title("(645) YouTube - Google Chrome", &words).as_deref(),
            Some("youtube")
        );
        assert_eq!(
            blocked_site_in_title("Instagram • Brave", &words).as_deref(),
            Some("instagram")
        );
        assert_eq!(
            blocked_site_in_title("youtubers notes - Google Docs", &words),
            None
        );
        assert!(
            is_browser("google chrome")
                && is_browser("microsoft edge")
                && !is_browser("visual studio code")
        );
    }

    #[test]
    fn remote_stop_near_the_end_counts_as_finished() {
        assert!(finished_with_other_device(0));
        assert!(finished_with_other_device(120));
        assert!(!finished_with_other_device(121));
        assert!(!finished_with_other_device(20 * 60));
    }

    #[test]
    fn announcements_respect_cooldown() {
        let now = Instant::now();
        assert!(should_announce(None, now));
        assert!(!should_announce(Some(now), now + Duration::from_secs(59)));
        assert!(should_announce(Some(now), now + Duration::from_secs(60)));
        assert!(should_announce(Some(now), now + Duration::from_secs(61)));
    }
}
