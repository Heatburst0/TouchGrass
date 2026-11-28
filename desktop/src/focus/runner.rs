use super::*;

pub(super) fn credited_interval(elapsed: Duration) -> i64 {
    elapsed.as_secs().min((2 * SAMPLE_SECS) as u64) as i64
}

/// Remote truth must be checked before announcing a resume, including expired plans.
pub(crate) fn run_resumed(
    sb: &Supabase,
    device: &str,
    cfg: &SessionConfig,
    publish: bool,
    mut state: resume::ResumeState,
) -> Result<bool> {
    if state.retire_if_other_user(sb)? {
        hosts::clear();
        return Ok(false);
    }
    state.armed = true;
    state.guard_device = Some(device.to_string());
    let stopped = if cfg.watch_remote_stop && state.observed_active {
        sb.get_active_session()
            .ok()
            .is_some_and(|row| resumed_remote_ended(row.as_ref(), &state.started_at))
    } else {
        false
    };
    let expired = state.resume_remaining(Utc::now()) == 0;
    if stopped || expired {
        let reason = if stopped {
            "ended from another device"
        } else {
            "interrupted \u{2014} TouchGrass was off"
        };
        state.end_early(device, reason);
        state.clear_shared = !stopped && (cfg.broadcast || publish);
        state.save();
        if let Err(e) = state.settle(sb) {
            crate::log_line(&format!("resume finalization: {e:#}"));
        }
        hosts::clear();
        let title = final_title(false, "ENDED_EARLY");
        let summary = if stopped {
            format!(
                "{} min productive \u{b7} ended from your phone",
                state.productive_secs / 60
            )
        } else {
            format!(
                "{} min productive \u{b7} didn't count \u{2014} TouchGrass was off",
                state.productive_secs / 60
            )
        };
        crate::log_line(&summary);
        overlay::banner(title, &summary, Tone::Warn);
        notify::toast(title, &summary);
        return Ok(false);
    }
    run_inner(sb, device, cfg, publish, || {}, Some(state))?;
    Ok(true)
}

pub(super) fn resumed_remote_ended(
    row: Option<&crate::supabase::ActiveSession>,
    started: &str,
) -> bool {
    row.is_none_or(|row| !row.active || !same_start(row.started_at.as_deref(), started))
}

pub(super) fn run_inner(
    sb: &Supabase,
    device_id: &str,
    cfg: &SessionConfig,
    publish_status: bool,
    on_started: impl FnOnce(),
    resume: Option<resume::ResumeState>,
) -> Result<()> {
    let resuming = resume.is_some();
    let mut state = match resume {
        Some(state) => state,
        None => resume::ResumeState::new(
            cfg,
            cfg.remote_start
                .clone()
                .unwrap_or_else(|| Utc::now().trunc_subsecs(3).to_rfc3339()),
            Some(sb.current_user_id()?),
            publish_status,
        )?,
    };
    state.armed = true;
    state.guard_device = Some(device_id.to_string());
    let mut remaining = state.resume_remaining(Utc::now());
    state.checkpoint(remaining);
    let allowed: Vec<String> = cfg.allowed_apps.iter().map(|s| s.to_lowercase()).collect();
    let blocked: Vec<String> = cfg.blocked_apps.iter().map(|s| s.to_lowercase()).collect();
    let quit: Vec<String> = cfg
        .force_quit_apps
        .iter()
        .map(|s| s.to_lowercase())
        .collect();

    if !resuming {
        hosts::clear();
    }
    while overlay::take_countdown_action().is_some() {}
    let shared_start = state.started_at.clone();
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

    let broadcast_active = !resuming
        && (cfg.broadcast || publish_status)
        && sb
            .set_active_session(&shared_start, device_id, broadcast_config(cfg))
            .is_ok();
    state.observed_active |= broadcast_active;
    state.save();
    on_started();

    overlay::set_session(cfg.label.as_deref().unwrap_or("Focus"), remaining);
    let title = if resuming {
        let left = remaining;
        format!(
            "Focus session resumed \u{b7} {}:{:02} left",
            left / 60,
            left % 60
        )
    } else if let Some(threshold) = cfg.auto_threshold_min {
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
    let mut body = if resuming {
        if cfg.broadcast || cfg.watch_remote_stop {
            "Blocking continues \u{b7} phone still locked".into()
        } else {
            "Blocking continues".into()
        }
    } else if cfg.auto_threshold_min.is_some() {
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
    if cfg.broadcast && !broadcast_active && !resuming {
        body.push_str(" · phone not reached (offline)");
    }
    overlay::banner(&title, &body, Tone::Good);
    if resuming {
        crate::log_line(&format!(
            "Resumed focus session \u{b7} {}:{:02} left",
            remaining / 60,
            remaining % 60
        ));
        notify::toast(&title, &body);
    }
    let mut last_block_notice: HashMap<String, Instant> = HashMap::new();
    let mut off_secs = state.off_task_secs; // total off-task seconds, for the live HUD

    let mut tracker = Tracker::new();
    let mut active_secs = state.productive_secs;
    let mut violations = state.violations;
    let mut by_app = state.by_app.clone(); // productive seconds per app
    let mut off_app = state.off_app.clone();
    let mut seen: HashSet<String> = HashSet::new(); // apps already reported this run
    let mut ran_full_time = true;
    let mut remote = RemoteStop {
        last_check: Instant::now() - Duration::from_secs(REMOTE_CHECK_SECS as u64),
        observed_active: state.observed_active,
        deferred: Vec::new(),
        local_end: false,
        started: shared_start.clone(),
    };
    let mut last_usage_flush = Instant::now();

    let mut last_checkpoint = Instant::now();
    let phases: Vec<_> = state
        .phases
        .iter()
        .map(|p| (p.focus, p.cycle, p.end))
        .collect();
    let total = (state.planned_end
        - chrono::DateTime::parse_from_rfc3339(&state.started_at)?.with_timezone(&Utc))
    .num_seconds();
    let mut elapsed = total - remaining;
    let mut previous_end =
        chrono::DateTime::parse_from_rfc3339(&state.started_at)?.with_timezone(&Utc);
    let mut first_resume_sample = resuming;
    'session: for (focus, cycle, end) in phases {
        let duration = (end - previous_end).num_seconds();
        previous_end = end;
        let block_secs = (duration - elapsed).max(0);
        elapsed = (elapsed - duration).max(0);
        if block_secs <= 0 {
            continue;
        }
        let resumed_phase = first_resume_sample;
        overlay::phase(focus, cycle, cfg.cycles, block_secs);
        overlay::stats(active_secs, off_secs);
        if !focus && !resumed_phase {
            overlay::banner(
                "Break",
                "Look away from the screen and stretch.",
                Tone::Warn,
            );
        }
        if focus && cycle > 1 && !resumed_phase {
            overlay::banner(
                &format!("Back to focus \u{b7} cycle {}/{}", cycle, cfg.cycles),
                "Stay in your allowed apps.",
                Tone::Good,
            );
        }
        let mut win_active = 0i64;
        let mut win_idle = 0i64;
        let mut first_sample = first_resume_sample && focus;
        first_resume_sample = false;
        let mut phase_left = block_secs;
        while phase_left > 0 {
            if state.retire_if_other_user(sb)? {
                return Ok(());
            }
            let interval = Duration::from_secs(SAMPLE_SECS.min(phase_left) as u64);
            let sample_start = Instant::now();
            if !first_sample && remote.wait_sample(sb, cfg.watch_remote_stop, interval) {
                ran_full_time = !remote.local_end && finished_with_other_device(remaining);
                break 'session;
            }
            // Reapply app rules on resume without crediting an unobserved sample.
            let sample_secs = if first_sample {
                0
            } else {
                credited_interval(sample_start.elapsed()).min(phase_left)
            };
            first_sample = false;
            phase_left -= sample_secs;
            remaining = (remaining - sample_secs).max(0);
            // Keep the in-memory guard current even between disk checkpoints.
            state.remaining_secs = Some(remaining);
            if last_checkpoint.elapsed() >= Duration::from_secs(30) {
                state.productive_secs = active_secs;
                state.off_task_secs = off_secs;
                state.violations = violations;
                state.by_app.clone_from(&by_app);
                state.off_app.clone_from(&off_app);
                state.observed_active = remote.observed_active;
                state.checkpoint(remaining);
                last_checkpoint = Instant::now();
            }
            if !focus {
                tracker.sample_active();
                let window = tracker.active_window_info();
                if tracker.engaged() {
                    let project = project::parse_project(&window.app, &window.title);
                    usage::record(&window.app, project.as_deref(), sample_secs);
                }
                if last_usage_flush.elapsed() >= Duration::from_secs(60) {
                    usage::flush(sb, device_id);
                    last_usage_flush = Instant::now();
                }
                continue;
            }
            let active = tracker.sample_active();
            let engaged = tracker.engaged();
            let window = tracker.active_window_info();
            let display_name = window.display_name();
            let (app, pid) = (window.app, window.pid);
            // Quota time counts the app being open (idle cutoff); session scoring below
            // still uses real input activity.
            if engaged {
                let project = project::parse_project(&app, &window.title);
                usage::record(&app, project.as_deref(), sample_secs);
            }
            if last_usage_flush.elapsed() >= Duration::from_secs(60) {
                usage::flush(sb, device_id);
                last_usage_flush = Instant::now();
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
            if !app.is_empty() && seen.insert(app.clone()) {
                let _ = sb.upsert_device_app(device_id, &app, &display_name);
            }
            // A blocked site is off-task even inside an allowed browser.
            let on_task = blocked_site.is_none() && allowed.iter().any(|a| app.contains(a));
            if active {
                win_active += sample_secs;
            } else {
                win_idle += sample_secs;
            }
            if active && on_task {
                active_secs += sample_secs;
                *by_app.entry(app.clone()).or_default() += sample_secs;
            } else if active {
                violations += i64::from(sample_secs > 0);
                off_secs += sample_secs;
                *off_app.entry(app.clone()).or_default() += sample_secs;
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
    }

    let ended = Utc::now();
    let focused_min = active_secs / 60;
    let planned = cfg.cycles * cfg.focus_min;
    let outcome = session_outcome(ran_full_time, active_secs, planned * 60);

    state.productive_secs = active_secs;
    state.off_task_secs = off_secs;
    state.violations = violations;
    state.by_app = by_app;
    state.off_app.clone_from(&off_app);
    state.terminal = Some(state.record(device_id, ran_full_time, ended));
    state.clear_shared =
        cfg.broadcast || publish_status || (remote.local_end && cfg.watch_remote_stop);
    state.save();
    control::finish();
    hosts::clear();
    overlay::clear_hud();
    if let Err(e) = state.settle(sb) {
        crate::log_line(&format!(
            "final record queued on live snapshot fallback: {e:#}"
        ));
    }
    usage::flush(sb, device_id);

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
        "Session complete: {}/{} focus min productive · {} off-task switches. Queued for sync.",
        focused_min, planned, violations
    );
    Ok(())
}
