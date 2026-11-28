use super::*;

#[test]
fn countdown_actions_use_target_identity_even_after_work_or_window_changes() {
    let mut autofocus = AutoFocus::default();
    let mut targets = vec![WorkTarget {
        id: "code".into(),
        app_name: "code".into(),
        auto_focus: true,
        auto_focus_after_min: 10,
        ..WorkTarget::default()
    }];
    assert!(countdown_target("code", true, &targets, &autofocus).is_err());
    autofocus.observe(5, 5, true, "code", None, &targets);
    // Remaining time is well outside the display interval; no current app or
    // engagement is needed to honour a click already delivered by the prompt.
    assert!(countdown_target("code", true, &targets, &autofocus).is_ok());
    autofocus.observe(100, 95, false, "browser", None, &targets);
    assert!(countdown_target("code", true, &targets, &autofocus).is_ok());
    assert!(countdown_target("code", false, &targets, &autofocus).is_err());
    assert!(countdown_target("missing", true, &targets, &autofocus).is_err());
    targets[0].enabled = false;
    assert!(countdown_target("code", true, &targets, &autofocus).is_err());
    targets[0].enabled = true;
    targets[0].auto_focus = false;
    assert!(countdown_target("code", true, &targets, &autofocus).is_err());
    targets[0].auto_focus = true;
    assert!(autofocus.fire_now("code")); // reset active time must not reject a click
    assert!(countdown_target("code", true, &targets, &autofocus).is_err());
    use overlay::CountdownAction::{Dismiss, StartNow};
    assert_eq!(
        auto::pending_start_action(
            "code",
            [("code".into(), StartNow), ("code".into(), Dismiss)]
        ),
        Some(Dismiss)
    );
    assert_eq!(
        auto::pending_start_action(
            "code",
            [("other".into(), Dismiss), ("code".into(), StartNow)]
        ),
        Some(StartNow)
    );
}

#[test]
fn early_wakeups_do_not_advance_the_sampling_clock() {
    let start = Instant::now();
    let mut last = start;
    let mut samples = Vec::new();
    // Realtime may wake us several times between normal usage samples.
    for second in [0, 1, 2, 4, 5, 5, 6, 9, 10, 11, 30, 31, 34, 35] {
        if sample_due(&mut last, start + Duration::from_secs(second)) {
            samples.push(second);
        }
    }
    assert_eq!(samples, vec![5, 10, 30, 35]);
}
use serde_json::json;

fn utc(value: &str) -> DateTime<Utc> {
    DateTime::parse_from_rfc3339(value)
        .unwrap()
        .with_timezone(&Utc)
}

fn schedule(time: &str, zone: &str) -> RemoteSchedule {
    serde_json::from_value(json!({
        "id": "test",
        "start_local_time": time,
        "timezone": zone,
        "recurrence": { "type": "DAILY" }
    }))
    .unwrap()
}

#[test]
fn parses_hhmm_with_defaults() {
    assert_eq!(parse_hhmm("14:35"), (14, 35));
    assert_eq!(parse_hhmm("09:00"), (9, 0));
    assert_eq!(parse_hhmm("junk"), (9, 0));
    assert_eq!(parse_hhmm(""), (9, 0));
}

#[test]
fn parses_daily_and_weekly_days_ignoring_unknown_names() {
    assert_eq!(parse_days(&json!({ "type": "DAILY" })), None);
    assert_eq!(
        parse_days(&json!({ "type": "WEEKLY", "days": ["MONDAY", "friday", "junk", 3] })),
        Some(HashSet::from([Weekday::Mon, Weekday::Fri]))
    );
}

#[test]
fn same_day_later_time() {
    assert_eq!(
        next_run_utc(&schedule("09:00", "UTC"), utc("2026-10-25T08:00:00Z")),
        Some(utc("2026-10-25T09:00:00Z"))
    );
}

#[test]
fn passed_time_runs_next_day() {
    for now in ["2026-10-25T10:00:00Z", "2026-10-25T09:00:00Z"] {
        assert_eq!(
            next_run_utc(&schedule("09:00", "UTC"), utc(now)),
            Some(utc("2026-10-26T09:00:00Z"))
        );
    }
}

#[test]
fn weekly_picks_next_matching_weekday() {
    let mut sched = schedule("09:00", "UTC");
    sched.recurrence = json!({ "type": "WEEKLY", "days": ["MONDAY"] });
    assert_eq!(
        next_run_utc(&sched, utc("2026-10-25T10:00:00Z")),
        Some(utc("2026-10-26T09:00:00Z"))
    );
    assert_eq!(
        next_run_utc(&sched, utc("2026-10-26T10:00:00Z")),
        Some(utc("2026-11-02T09:00:00Z"))
    );
}

#[test]
fn stored_timezone_changes_utc_time() {
    let now = utc("2026-10-25T00:00:00Z");
    assert_eq!(
        next_run_utc(&schedule("09:00", "Asia/Kolkata"), now),
        Some(utc("2026-10-25T03:30:00Z"))
    );
    assert_eq!(
        next_run_utc(&schedule("09:00", "UTC"), now),
        Some(utc("2026-10-25T09:00:00Z"))
    );
}

#[test]
fn weekday_uses_schedule_zone() {
    let mut sched = schedule("09:00", "Asia/Kolkata");
    sched.recurrence = json!({ "type": "WEEKLY", "days": ["MONDAY"] });
    // It is already Monday in Kolkata while UTC is still Sunday.
    assert_eq!(
        next_run_utc(&sched, utc("2026-10-25T23:00:00Z")),
        Some(utc("2026-10-26T03:30:00Z"))
    );
}

#[test]
fn invalid_or_missing_zone_falls_back_to_local() {
    let now = utc("2026-10-25T00:00:00Z");
    for zone in ["not/a-zone", ""] {
        let sched = schedule("09:00", zone);
        assert_eq!(
            next_run_utc(&sched, now),
            next_run_in_zone(&sched, now, Local)
        );
        assert!(next_run_utc(&sched, now).is_some());
    }
    let missing: RemoteSchedule =
        serde_json::from_value(json!({"id": "test", "start_local_time": "09:00"})).unwrap();
    assert!(missing.timezone.is_empty());
    assert_eq!(
        next_run_utc(&missing, now),
        next_run_in_zone(&missing, now, Local)
    );
}

#[test]
fn spring_forward_gap_skips_to_next_valid_day() {
    assert_eq!(
        next_run_utc(
            &schedule("02:30", "America/New_York"),
            utc("2026-03-08T05:00:00Z")
        ),
        Some(utc("2026-03-09T06:30:00Z"))
    );
}

#[test]
fn fall_back_uses_earliest_occurrence() {
    let sched = schedule("01:30", "America/New_York");
    assert_eq!(
        next_run_utc(&sched, utc("2026-11-01T04:00:00Z")),
        Some(utc("2026-11-01T05:30:00Z"))
    );
    assert_eq!(
        next_run_utc(&sched, utc("2026-11-01T06:00:00Z")),
        Some(utc("2026-11-02T06:30:00Z"))
    );
}

#[test]
fn session_config_defaults_and_policy() {
    let policy = Policy {
        allowed_apps: vec!["editor".into()],
        blocked_apps: vec!["game".into()],
        force_quit_apps: vec!["chat".into()],
        blocked_sites: vec!["example.com".into()],
    };
    let cfg = session_from_config(&json!({}), &policy);
    assert_eq!((cfg.focus_min, cfg.break_min, cfg.cycles), (25, 5, 1));
    assert!(!cfg.block_sites);
    assert!(cfg.watch_remote_stop);
    assert!(!cfg.broadcast);
    assert_eq!(cfg.allowed_apps, policy.allowed_apps);
    assert_eq!(cfg.blocked_apps, policy.blocked_apps);
    assert_eq!(cfg.force_quit_apps, policy.force_quit_apps);
    assert_eq!(cfg.blocked_sites, policy.blocked_sites);
}

#[test]
fn auto_config_clamps_duration_and_uses_target_gates() {
    for (duration, expected) in [(0, 5), (50, 50), (300, 240)] {
        let target = WorkTarget {
            label: "Build".into(),
            focus_min: duration,
            block_sites: false,
            block_phone: false,
            ..WorkTarget::default()
        };
        let cfg = auto_session_config(&target, &Policy::default());
        assert_eq!((cfg.focus_min, cfg.break_min, cfg.cycles), (expected, 0, 1));
        assert!(!cfg.block_sites);
        assert!(!cfg.broadcast);
        assert!(cfg.watch_remote_stop);
        assert_eq!(cfg.label.as_deref(), Some("Build"));
        assert_eq!(cfg.source.as_deref(), Some("AUTO"));
    }
    let cfg = auto_session_config(&WorkTarget::default(), &Policy::default());
    assert!(cfg.block_sites && cfg.broadcast);
}

#[test]
fn session_config_clamps_nonpositive_values() {
    for value in [0, -5] {
        let cfg = session_from_config(
            &json!({ "focusBlockMin": value, "breakMin": value, "cycles": value }),
            &Policy::default(),
        );
        assert_eq!((cfg.focus_min, cfg.break_min, cfg.cycles), (1, 0, 1));
        assert!(cfg.watch_remote_stop);
    }
}

#[test]
fn session_config_honors_site_block_gate() {
    for block_sites in [true, false] {
        let cfg = session_from_config(&json!({"blockSites": block_sites}), &Policy::default());
        assert_eq!(cfg.block_sites, block_sites);
        assert!(cfg.watch_remote_stop);
    }
}
