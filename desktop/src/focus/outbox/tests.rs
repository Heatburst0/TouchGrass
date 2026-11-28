use super::*;

#[test]
fn pending_roundtrip_keeps_retry_identity_account_and_clear_ownership() {
    let pending = Pending {
        user_id: Some("account".into()),
        record: RemoteFocusSession {
            id: "d7278f0b-9709-46ef-93fe-d006e759f660".into(),
            device_id: "laptop".into(),
            started_at: "2026-11-28T10:00:00Z".into(),
            ended_at: "2026-11-28T10:10:00Z".into(),
            planned_focus_min: 25,
            focused_min: 8,
            active_min: 8,
            cycles: 1,
            violations: 0,
            strict: false,
            outcome: "ENDED_EARLY".into(),
            config: serde_json::json!({"reason": "agent error"}),
        },
        clear_shared: true,
        remote_start: false,
    };
    let mut restored: Pending =
        serde_json::from_str(&serde_json::to_string(&pending).expect("json")).expect("pending");
    assert_eq!(restored.record.id, pending.record.id);
    assert_eq!(restored.record.started_at, pending.record.started_at);
    assert_eq!(restored.record.config["reason"], "agent error");
    assert!(restored.belongs_to("account"));
    assert!(!restored.belongs_to("another account"));
    assert!(restored.clear_shared);
    assert!(!restored.remote_start);
    restored.user_id = None;
    assert!(!restored.belongs_to("account"));
}
