use crate::config::Config;
use crate::focus::{run_session, SessionConfig};
use crate::realtime::{self, Event};
use crate::supabase::{Policy, RemoteSchedule, WorkTarget};
use crate::{autofocus::AutoFocus, overlay, project, tracker::Tracker, usage};
use anyhow::Result;
use chrono::{
    DateTime, Datelike, Duration as ChronoDuration, Local, NaiveTime, TimeZone, Utc, Weekday,
};
use chrono_tz::Tz;
use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

const POLL_SECS: u64 = 20;
const SAMPLE_SECS: u64 = 5;
const SYNC_SECS: u64 = 60;
const HEARTBEAT_SECS: u64 = 5 * 60;

mod auto;
#[cfg(test)]
use auto::auto_session_config;
pub(crate) use auto::target_label;
use auto::{countdown_target, start_auto_session};
mod projects;
use projects::ProjectDiscovery;

/// Advance the sampling clock only for a real five-second observation.
fn sample_due(last: &mut Instant, now: Instant) -> bool {
    if now.duration_since(*last) < Duration::from_secs(SAMPLE_SECS) {
        return false;
    }
    *last = now;
    true
}

fn recover_session(
    sb: &crate::supabase::Supabase,
    device_id: &str,
    pending: &mut bool,
) -> Option<crate::focus::ResumeState> {
    match crate::focus::recover(sb, device_id) {
        Ok(state) => {
            *pending = false;
            if state.is_none() {
                crate::hosts::clear();
            }
            state
        }
        Err(e) => {
            crate::log_line(&format!("session recovery (will retry): {e:#}"));
            None
        }
    }
}

/// Sample activity every five seconds; poll schedules/policy separately and
/// sync usage/targets each minute. Sessions take over sampling while they run.
pub fn watch(cfg: &mut Config) -> Result<()> {
    let device_id = cfg.device_id_or_new()?;
    let name = gethostname::gethostname().to_string_lossy().to_string();
    println!("Watching schedules + live sessions as \"{name}\"… (Ctrl+C to stop)");

    let sb = crate::supabase::Supabase::new(&cfg.supabase_url, &cfg.anon_key);
    // On a read error keep any existing block and retry; clear only after a
    // successful read shows nothing to resume.
    let mut recover_pending = true;
    let mut recovered = recover_session(&sb, &device_id, &mut recover_pending);
    crate::connection::start(cfg.clone(), sb.clone(), device_id.clone());
    let mut last_heartbeat = Instant::now();
    let mut handled_live: Option<String> = None;
    let mut rebuild_checked = false;
    let mut tracker = Tracker::new();
    let mut seen_apps: HashSet<String> = HashSet::new();
    let mut pending_apps: HashMap<String, String> = HashMap::new();
    let mut project_discovery = ProjectDiscovery::default();
    project_discovery.poll(&sb, &device_id);
    let started = Instant::now();
    let mut last_poll: Option<Instant> = None;
    let mut last_sync: Option<Instant> = None;
    let mut last_targets: Option<Instant> = None;
    let mut last_sample = Instant::now();
    let mut policy = Policy::default();
    let mut targets: Vec<WorkTarget> = Vec::new();
    let mut autofocus = AutoFocus::default();
    let mut countdown = crate::countdown::Lifecycle::default();
    let countdown_sync = crate::countdown::Sync::new(sb.clone(), device_id.clone());
    let mut live_session = false;
    let mut pending_schedule: Option<(DateTime<Utc>, String, SessionConfig)> = None;

    loop {
        if recover_pending {
            recovered = recover_session(&sb, &device_id, &mut recover_pending);
        }
        if let Some(state) = recovered.take() {
            rebuild_checked = true;
            let id = state.started_at.clone();
            let session_cfg = state.config.clone();
            let publish = state.publish_status;
            match crate::focus::run_resumed(&sb, &device_id, &session_cfg, publish, state) {
                Ok(ran) => {
                    if ran {
                        handled_live = Some(id);
                    }
                }
                Err(e) => crate::log_line(&format!("resume failed: {e:#}")),
            }
            autofocus.session_finished(started.elapsed().as_secs() as i64);
            tracker = Tracker::new();
            last_sample = Instant::now();
            continue;
        }
        if !rebuild_checked && !recover_pending && sb.access_token().is_ok() {
            rebuild_checked = true;
            match crate::focus::rebuild(&sb, &device_id) {
                Ok(state) => recovered = state,
                Err(e) => {
                    rebuild_checked = false;
                    crate::log_line(&format!("remote recovery: {e:#}"));
                }
            }
            if recovered.is_some() {
                continue;
            }
        }
        let interval = Duration::from_secs(SAMPLE_SECS);
        for event in realtime::wait(interval.saturating_sub(last_sample.elapsed())) {
            match event {
                Event::CountdownAction | Event::EndFocus => {}
                Event::Countdowns => countdown_sync.update(&sb, countdown.row.as_ref(), true),
                Event::ActiveSession => last_poll = None,
                Event::Schedules | Event::Policy => {
                    last_poll = None;
                    pending_schedule = None; // revalidate imminent starts against changed rules
                }
                Event::WorkTargets => last_targets = None,
            }
        }
        while let Some(remote) = countdown_sync.take_skip() {
            if countdown.row.as_ref().is_some_and(|r| remote.skipped(r)) {
                if let Some(target) = targets.iter().find(|t| t.id == remote.target_id) {
                    autofocus.dismiss(&target.id);
                    crate::countdown::event(&sb, &device_id, target, "skipped");
                    crate::log_line(&format!("auto-focus skipped from phone: {}", target.label));
                    overlay::banner(
                        "Skipped from your phone",
                        &overlay::skip_text(&target_label(target)),
                        overlay::Tone::Warn,
                    );
                    overlay::countdown(None);
                    countdown.clear();
                    countdown_sync.update(&sb, None, false);
                }
            }
        }
        // Clicks are handled before periodic network work or a new foreground sample.
        let ready = started.elapsed() >= Duration::from_secs(SYNC_SECS) && !live_session;
        let mut requested = None;
        while let Some((id, action)) = overlay::take_countdown_action() {
            match countdown_target(&id, ready && requested.is_none(), &targets, &autofocus) {
                Ok(target) => match action {
                    overlay::CountdownAction::Hide => {}
                    overlay::CountdownAction::Dismiss => {
                        autofocus.dismiss(&id);
                        overlay::banner(
                            "Skipped this time",
                            &overlay::skip_text(&target_label(target)),
                            overlay::Tone::Warn,
                        );
                        countdown.clear();
                        countdown_sync.update(&sb, None, false);
                        crate::countdown::event(&sb, &device_id, target, "skipped");
                        overlay::countdown(None);
                        crate::log_line(&format!("auto-focus dismissed: {}", target.label));
                    }
                    overlay::CountdownAction::StartNow => {
                        if autofocus.fire_now(&id) {
                            requested = Some(target.clone());
                        }
                    }
                },
                Err(reason) => {
                    if action == overlay::CountdownAction::Dismiss {
                        overlay::countdown(None);
                    } else if action != overlay::CountdownAction::Hide {
                        overlay::banner(reason, "", overlay::Tone::Warn);
                    }
                }
            }
        }
        if let Some(target) = requested {
            overlay::countdown(None);
            countdown.clear();
            if start_auto_session(
                &sb,
                &device_id,
                &target,
                &policy,
                &mut autofocus,
                false,
                || countdown_sync.update(&sb, None, false),
            ) {
                autofocus.session_finished(started.elapsed().as_secs() as i64);
                tracker = Tracker::new();
                last_sample = Instant::now();
                pending_schedule = None;
                live_session = false;
            } else {
                last_poll = None;
            }
            continue;
        }
        if last_sync.is_none_or(|at| at.elapsed() >= Duration::from_secs(SYNC_SECS)) {
            last_sync = Some(Instant::now());
            usage::flush(&sb, &device_id);
        }
        // Heartbeat so the phone can show the agent as online while the laptop is idle.
        if last_heartbeat.elapsed() >= Duration::from_secs(HEARTBEAT_SECS) {
            last_heartbeat = Instant::now();
            let _ = sb.upsert_device(&device_id, &name);
        }
        if last_targets.is_none_or(|at| at.elapsed() >= Duration::from_secs(SYNC_SECS)) {
            last_targets = Some(Instant::now());
            match sb.list_work_targets() {
                Ok(list) => targets = list,
                Err(e) => eprintln!("work targets sync: {e}"), // retain last good list
            }
        }

        // Keep sampling during the wait for an imminent scheduled session.
        let due = pending_schedule
            .as_ref()
            .is_some_and(|(at, _, _)| *at <= Utc::now());
        if let Some((_, title, scfg)) = due.then(|| pending_schedule.take()).flatten() {
            countdown.clear();
            countdown_sync.update(&sb, None, false);
            println!("Starting scheduled \"{title}\"…");
            overlay::countdown(None);
            if let Err(e) = run_session(&sb, &device_id, &scfg) {
                eprintln!("session failed: {e}");
            }
            autofocus.session_finished(started.elapsed().as_secs() as i64);
            tracker = Tracker::new();
            last_sample = Instant::now();
            continue;
        }

        if last_poll.is_none_or(|at| at.elapsed() >= Duration::from_secs(POLL_SECS)) {
            last_poll = Some(Instant::now());
            countdown_sync.update(&sb, countdown.row.as_ref(), countdown.row.is_some());
            policy = crate::resolve_policy(&sb, cfg);

            // Passively discover foreground apps so the phone's rules picker fills in
            // even before any session runs.
            project_discovery.poll(&sb, &device_id);
            pending_apps.retain(|app, display_name| {
                if sb.upsert_device_app(&device_id, app, display_name).is_ok() {
                    seen_apps.insert(app.clone());
                    false
                } else {
                    true
                }
            });

            // 1) A live session started on another device (phone "sync to laptop").
            let active_check = sb.get_active_session();
            if active_check.is_err() {
                live_session = false;
            }
            if let Ok(active) = active_check {
                live_session = active.as_ref().is_some_and(|a| a.is_live(Utc::now()));
                if live_session {
                    countdown.clear();
                    countdown_sync.update(&sb, None, false);
                    overlay::countdown(None);
                }
                if let Some(a) = active {
                    if a.is_live(Utc::now())
                        && a.started_at != handled_live
                        && a.origin_device_id.as_deref() != Some(device_id.as_str())
                    {
                        handled_live = a.started_at.clone();
                        println!("Joining a live focus session started on another device…");
                        let mut scfg = session_from_config(&a.config, &policy);
                        scfg.remote_start = a.started_at.clone();
                        overlay::countdown(None);
                        if let Err(e) = run_session(&sb, &device_id, &scfg) {
                            eprintln!("live session failed: {e}");
                        }
                        autofocus.session_finished(started.elapsed().as_secs() as i64);
                        tracker = Tracker::new();
                        last_sample = Instant::now();
                        pending_schedule = None;
                        continue;
                    }
                }
            }

            // 2) Scheduled DESKTOP sessions.
            let now = Utc::now();
            let schedules = sb.list_schedules().unwrap_or_default();
            let next = schedules
                .iter()
                .filter(|s| {
                    s.enabled
                        && s.target_platforms
                            .iter()
                            .any(|p| p.eq_ignore_ascii_case("DESKTOP"))
                })
                .filter_map(|s| next_run_utc(s, now).map(|t| (t, s)))
                .min_by_key(|(t, _)| *t);

            pending_schedule = None;
            if let Some((at, sched)) = next {
                let wait = (at - Utc::now()).num_seconds().max(0) as u64;
                if wait <= POLL_SECS {
                    let title = if sched.title.is_empty() {
                        "Focus".to_string()
                    } else {
                        sched.title.clone()
                    };
                    let scfg = SessionConfig {
                        strict: false,
                        remote_start: None,
                        focus_min: sched.focus_block_min.max(1),
                        break_min: sched.break_min.max(0),
                        cycles: sched.cycles.max(1),
                        allowed_apps: policy.allowed_apps.clone(),
                        blocked_apps: policy.blocked_apps.clone(),
                        force_quit_apps: policy.force_quit_apps.clone(),
                        blocked_sites: policy.blocked_sites.clone(),
                        block_sites: true, // scheduled desktop sessions enforce the policy's site list
                        watch_remote_stop: false,
                        broadcast: false,
                        label: Some(title.clone()),
                        source: Some("SCHEDULED".into()),
                        auto_threshold_min: None,
                    };
                    pending_schedule = Some((at, title, scfg));
                }
            }
        }

        // Early invalidations can poll, but never create extra usage samples.
        let sampled_at = Instant::now();
        let sample = if sample_due(&mut last_sample, sampled_at) {
            let foreground = overlay::foreground_window();
            // Quotas count only slices with real keyboard/mouse input; auto-focus
            // (`active` below) keeps a short grace for reading/thinking.
            let input = tracker.sample_active();
            let active = tracker.engaged();
            let window = tracker.active_window_info();
            // Our own card or tray menu in front (hovering/clicking it, opening the
            // tray) is transparent: no usage, no streak gap, no countdown(None).
            if window.is_own_process() {
                None
            } else {
                let project = project::parse_project(&window.app, &window.title);
                if input {
                    usage::record(&window.app, project.as_deref(), SAMPLE_SECS as i64);
                }
                if !window.app.is_empty() && !seen_apps.contains(&window.app) {
                    pending_apps.insert(window.app.clone(), window.display_name());
                }
                Some((active, window, project, foreground))
            }
        } else {
            None
        };

        let ready = started.elapsed() >= Duration::from_secs(SYNC_SECS) && !live_session;
        let fired = sample.as_ref().and_then(|(active, window, project, _)| {
            autofocus.observe(
                started.elapsed().as_secs() as i64,
                SAMPLE_SECS as i64,
                *active,
                &window.app,
                project.as_deref(),
                &targets,
            )
        });
        if let Some(target) = fired {
            let late_action = auto::pending_start_action(
                &target.id,
                std::iter::from_fn(overlay::take_countdown_action),
            );
            if late_action == Some(overlay::CountdownAction::Dismiss) {
                autofocus.dismiss(&target.id);
                countdown.clear();
                countdown_sync.update(&sb, None, false);
                overlay::countdown(None);
                crate::countdown::event(&sb, &device_id, &target, "skipped");
                overlay::banner(
                    "Skipped this time",
                    &overlay::skip_text(&target_label(&target)),
                    overlay::Tone::Warn,
                );
                continue;
            }
            countdown.clear();
            overlay::countdown(None);
            if !ready {
                countdown_sync.update(&sb, None, false);
                autofocus.defer(&target.id);
                if live_session && autofocus.notify_waiting(&target.id) {
                    overlay::banner(
                        "Auto-focus waiting \u{2014} a focus session is already running",
                        "",
                        overlay::Tone::Warn,
                    );
                }
            } else if start_auto_session(
                &sb,
                &device_id,
                &target,
                &policy,
                &mut autofocus,
                late_action != Some(overlay::CountdownAction::StartNow),
                || countdown_sync.update(&sb, None, false),
            ) {
                autofocus.session_finished(started.elapsed().as_secs() as i64);
                tracker = Tracker::new();
                last_sample = Instant::now();
                pending_schedule = None;
                live_session = false;
                continue;
            } else {
                last_poll = None;
                continue;
            }
        }
        let upcoming = ready
            .then(|| {
                sample.as_ref().and_then(|(_, window, project, _)| {
                    autofocus.upcoming(&window.app, project.as_deref(), &targets)
                })
            })
            .flatten()
            .filter(|u| tracker.engaged() && u.remaining_secs <= overlay::COUNTDOWN_SECS);
        if sample.is_some() || !ready {
            let valid = ready
                && countdown.row.as_ref().is_none_or(|r| {
                    autofocus.countdown_armed(&r.target_id)
                        && targets
                            .iter()
                            .any(|t| t.id == r.target_id && t.enabled && t.auto_focus)
                });
            if !valid {
                overlay::reset_countdown();
            }
            countdown.observe(
                &device_id,
                upcoming.as_ref().map(|u| (&u.target, u.remaining_secs)),
                Utc::now(),
                valid,
            );
            countdown_sync.update(&sb, countdown.row.as_ref(), false);
        }
        if let Some(u) = upcoming {
            if let Some((_, window, _, foreground)) = sample.as_ref() {
                overlay::countdown(Some(overlay::CountdownInfo {
                    target_id: u.target.id.clone(),
                    label: target_label(&u.target),
                    focus_min: u.target.focus_min.clamp(5, 240),
                    remaining_secs: u.remaining_secs,
                    sampled_at,
                    foreground: *foreground,
                    pid: u32::try_from(window.pid).unwrap_or(0),
                    app_name: window.display_name(),
                    block_sites: u.target.block_sites,
                    block_phone: u.target.block_phone,
                }));
            }
        } else if sample.is_some() || !ready {
            overlay::countdown(None);
        }
    }
}

/// Build a session from the phone's active_sessions.config + this laptop's policy.
pub(crate) fn session_from_config(config: &serde_json::Value, p: &Policy) -> SessionConfig {
    let get = |k: &str, d: i64| config.get(k).and_then(|v| v.as_i64()).unwrap_or(d);
    let block_sites = config
        .get("blockSites")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    SessionConfig {
        strict: config
            .get("strict")
            .and_then(|v| v.as_bool())
            .unwrap_or(false),
        remote_start: None,
        focus_min: get("focusBlockMin", 25).max(1),
        break_min: get("breakMin", 5).max(0),
        cycles: get("cycles", 1).max(1),
        allowed_apps: p.allowed_apps.clone(),
        blocked_apps: p.blocked_apps.clone(),
        force_quit_apps: p.force_quit_apps.clone(),
        blocked_sites: p.blocked_sites.clone(),
        block_sites,
        watch_remote_stop: true, // phone owns this live session; stop when it clears active_sessions
        broadcast: false,
        label: config
            .get("label")
            .and_then(|v| v.as_str())
            .map(str::to_string),
        auto_threshold_min: None,
        source: config
            .get("source")
            .and_then(|v| v.as_str())
            .map(str::to_string),
    }
}

/// Find the next occurrence in the stored zone, falling back to the device zone.
fn next_run_utc(sched: &RemoteSchedule, now: DateTime<Utc>) -> Option<DateTime<Utc>> {
    match sched.timezone.parse::<Tz>() {
        Ok(zone) => next_run_in_zone(sched, now, zone),
        Err(_) => next_run_in_zone(sched, now, Local),
    }
}

/// Search local calendar dates, skipping DST gaps and choosing the earlier fold.
fn next_run_in_zone<T: TimeZone>(
    sched: &RemoteSchedule,
    now: DateTime<Utc>,
    zone: T,
) -> Option<DateTime<Utc>> {
    let (h, m) = parse_hhmm(&sched.start_local_time);
    let time = NaiveTime::from_hms_opt(h, m, 0)?;
    let days = parse_days(&sched.recurrence);
    for i in 0..8 {
        let date = now.with_timezone(&zone).date_naive() + ChronoDuration::days(i);
        let runs = match &days {
            None => true,
            Some(set) => set.contains(&date.weekday()),
        };
        if !runs {
            continue;
        }
        if let Some(dt) = zone.from_local_datetime(&date.and_time(time)).earliest() {
            let utc = dt.with_timezone(&Utc);
            if utc > now {
                return Some(utc);
            }
        }
    }
    None
}

fn parse_hhmm(s: &str) -> (u32, u32) {
    let mut parts = s.split(':');
    let h = parts.next().and_then(|x| x.parse().ok()).unwrap_or(9);
    let m = parts.next().and_then(|x| x.parse().ok()).unwrap_or(0);
    (h, m)
}

/// None = every day; Some(set) = only those weekdays.
fn parse_days(recurrence: &serde_json::Value) -> Option<HashSet<Weekday>> {
    let t = recurrence
        .get("type")
        .and_then(|v| v.as_str())
        .unwrap_or("DAILY");
    if t.eq_ignore_ascii_case("DAILY") {
        return None;
    }
    let mut set = HashSet::new();
    if let Some(arr) = recurrence.get("days").and_then(|v| v.as_array()) {
        for d in arr {
            if let Some(w) = d.as_str().and_then(weekday_from) {
                set.insert(w);
            }
        }
    }
    Some(set)
}

fn weekday_from(name: &str) -> Option<Weekday> {
    match name.to_uppercase().as_str() {
        "MONDAY" => Some(Weekday::Mon),
        "TUESDAY" => Some(Weekday::Tue),
        "WEDNESDAY" => Some(Weekday::Wed),
        "THURSDAY" => Some(Weekday::Thu),
        "FRIDAY" => Some(Weekday::Fri),
        "SATURDAY" => Some(Weekday::Sat),
        "SUNDAY" => Some(Weekday::Sun),
        _ => None,
    }
}

#[cfg(test)]
mod tests;
