use super::*;

#[test]
fn auto_broadcast_preserves_session_options_and_attribution() {
    let cfg = SessionConfig {
        strict: false,
        remote_start: None,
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
            "blockSites": true, "blockPhone": true, "strict": false,
            "source": "AUTO", "label": "Build TouchGrass",
        })
    );
}

#[test]
fn local_auto_ignores_stale_inactive_row_until_shared_activity() {
    let mut observed = false;
    assert!(!remote_stop_requested(false, true, &mut observed));
    assert!(!remote_stop_requested(true, true, &mut observed));
    assert!(remote_stop_requested(false, true, &mut observed));
    assert!(!remote_stop_requested(false, false, &mut observed));
    assert!(same_start(
        Some("2026-01-01T00:00:00Z"),
        "2026-01-01T00:00:00+00:00"
    ));
    // Joined and broadcast sessions already know the shared session exists.
    assert!(remote_stop_requested(false, true, &mut true));
}

#[test]
fn outcome_requires_full_time_and_productivity() {
    assert_eq!(
        final_title(true, session_outcome(true, 0, 100)),
        "Session over — not enough on-task time to count"
    );
    assert_eq!(
        final_title(false, session_outcome(false, 100, 100)),
        "Focus session ended early"
    );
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
