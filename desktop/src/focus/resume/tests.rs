use super::*;

fn state() -> ResumeState {
    let cfg = SessionConfig {
        strict: true,
        remote_start: None,
        focus_min: 10,
        break_min: 5,
        cycles: 2,
        allowed_apps: vec![],
        blocked_apps: vec![],
        force_quit_apps: vec![],
        blocked_sites: vec![],
        block_sites: true,
        watch_remote_stop: true,
        broadcast: false,
        label: Some("Work".into()),
        source: None,
        auto_threshold_min: None,
    };
    ResumeState::new(
        &cfg,
        "2026-11-28T10:00:00Z".into(),
        Some("account".into()),
        false,
    )
    .expect("valid state")
}

#[test]
fn resume_keeps_deadlines_and_skips_elapsed_focus_and_breaks() {
    let mut s = state();
    s.last_checkpoint_utc = Some(
        DateTime::parse_from_rfc3339(&s.started_at)
            .expect("date")
            .with_timezone(&Utc),
    );
    s.remaining_secs = Some(25 * 60);
    let now = DateTime::parse_from_rfc3339("2026-11-28T10:12:00Z")
        .expect("date")
        .with_timezone(&Utc);
    assert_eq!(s.remaining(now), 13 * 60);
    assert_eq!(s.resume_remaining(now), 13 * 60);
    let current = s.phases.iter().find(|p| p.end > now).expect("break");
    assert!(!current.focus);
    assert_eq!((current.end - now).num_seconds(), 3 * 60);
    let now = now + Duration::minutes(5);
    let current = s.phases.iter().find(|p| p.end > now).expect("focus");
    assert!(current.focus);
    assert_eq!(current.cycle, 2);
    assert_eq!((current.end - now).num_seconds(), 8 * 60);
}

#[test]
fn clock_gaps_preserve_saved_time_when_backwards_or_implausible() {
    let mut s = state();
    let checkpoint = DateTime::parse_from_rfc3339(&s.started_at)
        .expect("date")
        .with_timezone(&Utc);
    s.last_checkpoint_utc = Some(checkpoint);
    s.remaining_secs = Some(600);
    for (gap, expected) in [
        (-1, 600),
        (-3600, 600),
        (0, 600),
        (60, 540),
        (600, 0),
        (86400, 0),
        (86401, 600),
    ] {
        assert_eq!(
            s.resume_remaining(checkpoint + Duration::seconds(gap)),
            expected
        );
    }
    use crate::focus::runner::credited_interval;
    assert_eq!(credited_interval(std::time::Duration::from_secs(5)), 5);
    assert_eq!(credited_interval(std::time::Duration::from_secs(3600)), 10);
    assert_eq!(credited_interval(std::time::Duration::ZERO), 0);
}

#[test]
fn resume_remote_truth_rejects_missing_inactive_or_replaced_rows() {
    use crate::focus::runner::resumed_remote_ended;
    let started = "2026-11-28T10:00:00Z";
    assert!(resumed_remote_ended(None, started));
    for (active, remote, ended) in [
        (true, "2026-11-28T15:30:00+05:30", false),
        (false, started, true),
        (true, "2026-11-28T10:01:00Z", true),
        (true, "invalid", true),
    ] {
        let row =
            serde_json::from_value(serde_json::json!({"active": active, "started_at": remote}))
                .expect("row");
        assert_eq!(resumed_remote_ended(Some(&row), started), ended);
    }
}

#[test]
fn expired_offline_uses_only_saved_productivity_and_stable_record_id() {
    let mut s = state();
    s.productive_secs = 239;
    assert_eq!(s.remaining(s.planned_end + Duration::hours(1)), 0);
    s.end_early("device", "interrupted \u{2014} TouchGrass was off");
    let record = s.terminal.as_ref().expect("terminal");
    assert_eq!(record.outcome, "ENDED_EARLY");
    assert_eq!(record.active_min, 3);
    assert_eq!(record.id, s.record("device", true, s.planned_end).id);
    assert_eq!(record.started_at, s.started_at);
    s.productive_secs = 600;
    s.end_early("device", "interrupted \u{2014} TouchGrass was off");
    assert_eq!(s.terminal.as_ref().expect("record").outcome, "ENDED_EARLY");
}

#[test]
fn corrupt_and_foreign_files_are_rejected_and_terminal_state_survives() {
    assert!(decode("{", Some("account")).is_err());
    let mut s = state();
    let text = serde_json::to_string(&s).expect("json");
    assert!(decode(&text, Some("other-account")).is_err());
    assert!(decode(&text, None).is_ok()); // cached identity permits offline enforcement
    assert!(decode(&text, Some("account")).is_ok());
    for (field, value) in [
        ("remaining_secs", serde_json::json!(-1)),
        ("remaining_secs", serde_json::json!(999999)),
        ("productive_secs", serde_json::json!(i64::MAX)),
        ("off_task_secs", serde_json::json!(-1)),
        ("by_app", serde_json::json!({"code": -1})),
    ] {
        let mut edited: serde_json::Value = serde_json::from_str(&text).expect("json");
        edited[field] = value;
        assert!(
            decode(&edited.to_string(), Some("account")).is_err(),
            "{field}"
        );
    }
    s.planned_end += Duration::seconds(1);
    assert!(decode(&serde_json::to_string(&s).expect("json"), Some("account")).is_err());
    let mut s = state();
    s.terminal = Some(s.record("device", false, s.planned_end));
    s.recorded = true;
    let restored =
        decode(&serde_json::to_string(&s).expect("json"), Some("account")).expect("valid");
    assert!(restored.recorded);
    assert_eq!(
        restored.terminal.as_ref().expect("final record").id,
        s.record_id
    );
}

#[test]
fn snapshot_read_retries_transient_errors_and_never_treats_them_as_corrupt() {
    use std::io::{Error, ErrorKind};
    let mut calls = 0;
    let mut pauses = 0;
    let text = read_snapshot(
        || {
            calls += 1;
            if calls < 3 {
                Err(Error::from(ErrorKind::PermissionDenied))
            } else {
                Ok("{}".into())
            }
        },
        || pauses += 1,
    )
    .expect("recovered read");
    assert_eq!((text.as_deref(), pauses), (Some("{}"), 2));

    let mut calls = 0;
    let err = read_snapshot(
        || {
            calls += 1;
            Err(Error::from(ErrorKind::PermissionDenied))
        },
        || {},
    )
    .expect_err("persistent read error surfaces instead of quarantine");
    assert_eq!((err.kind(), calls), (ErrorKind::PermissionDenied, 5));

    let missing = read_snapshot(|| Err(Error::from(ErrorKind::NotFound)), || {});
    assert!(missing.expect("missing file").is_none());
}

#[test]
fn rebuild_skips_pending_finalizations_foreign_rows_and_expired_plans() {
    let started = "2026-11-28T10:00:00Z";
    let now = DateTime::parse_from_rfc3339("2026-11-28T10:05:00Z")
        .expect("date")
        .with_timezone(&Utc);
    let row = |origin: &str, strict: bool| -> crate::supabase::ActiveSession {
        serde_json::from_value(serde_json::json!({
            "active": true,
            "started_at": started,
            "origin_device_id": origin,
            "config": {"focusBlockMin": 25, "cycles": 1, "strict": strict},
        }))
        .expect("row")
    };
    let none = std::collections::HashSet::new();
    assert!(rebuild_allowed(&row("laptop", false), "laptop", &none, now));
    assert!(rebuild_allowed(&row("phone", true), "laptop", &none, now));
    assert!(!rebuild_allowed(&row("phone", false), "laptop", &none, now));
    // Ended locally but the clear is still queued: must not be resurrected.
    let pending = std::collections::HashSet::from(["2026-11-28T15:30:00+05:30".to_string()]);
    assert!(!rebuild_allowed(
        &row("laptop", false),
        "laptop",
        &pending,
        now
    ));

    let s = state();
    assert!(unexpired_rebuild(state(), s.planned_end - Duration::seconds(1)).is_some());
    assert!(unexpired_rebuild(state(), s.planned_end).is_none());
    assert!(unexpired_rebuild(state(), s.planned_end + Duration::seconds(60)).is_none());
}
