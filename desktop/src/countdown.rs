use crate::supabase::{Supabase, WorkTarget};
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use serde::{Deserialize, Serialize};
use std::sync::{mpsc, Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Row {
    pub device_id: String,
    pub target_id: String,
    pub label: String,
    pub focus_min: i64,
    pub ends_at: DateTime<Utc>,
    #[serde(default)]
    pub remaining_secs: i64,
    pub updated_at: DateTime<Utc>,
    pub skip_requested_at: Option<DateTime<Utc>>,
}

impl Row {
    pub fn skipped(&self, shown: &Row) -> bool {
        self.device_id == shown.device_id
            && self.target_id == shown.target_id
            && self.updated_at == shown.updated_at
            && self.skip_requested_at.is_some()
    }
}

#[derive(Default)]
pub struct Lifecycle {
    pub row: Option<Row>,
    absent_since: Option<DateTime<Utc>>,
}

impl Lifecycle {
    pub fn clear(&mut self) {
        self.row = None;
        self.absent_since = None;
    }

    pub fn observe(
        &mut self,
        device: &str,
        upcoming: Option<(&WorkTarget, i64)>,
        now: DateTime<Utc>,
        valid: bool,
    ) {
        if !valid {
            self.clear();
            return;
        }
        if let Some((target, remaining)) = upcoming {
            self.absent_since = None;
            let ends_at = now + ChronoDuration::seconds(remaining);
            if self.row.as_ref().is_none_or(|r| r.target_id != target.id) {
                self.row = Some(Row {
                    device_id: device.into(),
                    target_id: target.id.clone(),
                    label: crate::schedule::target_label(target),
                    focus_min: target.focus_min.clamp(5, 240),
                    ends_at,
                    remaining_secs: remaining,
                    updated_at: DateTime::from_timestamp_micros(now.timestamp_micros())
                        .unwrap_or(now),
                    skip_requested_at: None,
                });
            } else if let Some(row) = &mut self.row {
                row.remaining_secs = remaining;
                if (row.ends_at - ends_at).num_milliseconds().abs() > 10_000 {
                    row.ends_at = ends_at;
                }
            }
        } else if self.row.is_some() {
            let absent = *self.absent_since.get_or_insert(now);
            if (now - absent).num_seconds() > crate::autofocus::GAP_TOLERANCE_SECS {
                self.clear();
            }
        }
    }
}

struct Desired {
    sb: Supabase,
    row: Option<Row>,
    revision: u64,
    poll: bool,
}

pub struct Sync {
    state: Arc<(Mutex<Desired>, Condvar)>,
    skips: mpsc::Receiver<Row>,
}

impl Sync {
    pub fn new(sb: Supabase, device: String) -> Self {
        let state = Arc::new((
            Mutex::new(Desired {
                sb,
                row: None,
                revision: 1,
                poll: true,
            }),
            Condvar::new(),
        ));
        let (tx, skips) = mpsc::channel();
        let shared = state.clone();
        std::thread::spawn(move || {
            let mut last_write = Instant::now();
            let mut written = 0;
            let mut retry_secs = 1;
            let mut written_row: Option<Row> = None;
            loop {
                let (lock, wake) = &*shared;
                let desired = lock.lock().unwrap_or_else(|e| e.into_inner());
                let (mut desired, _) = wake
                    .wait_timeout_while(desired, Duration::from_secs(20), |d| {
                        d.revision == written && !d.poll
                    })
                    .unwrap_or_else(|e| e.into_inner());
                let (sb, row, revision) =
                    (desired.sb.clone(), desired.row.clone(), desired.revision);
                let poll = desired.poll;
                desired.poll = false;
                drop(desired);
                // Check first so a deadline adjustment cannot erase a pending phone skip.
                if let Ok(Some(remote)) = if row.is_some() || poll {
                    sb.countdown_skip(&device)
                } else {
                    Ok(None)
                } {
                    if row.as_ref().is_some_and(|r| remote.skipped(r)) {
                        written = revision;
                        let _ = tx.send(remote);
                        crate::realtime::publish([crate::realtime::Event::CountdownAction]);
                        continue;
                    }
                }
                if revision != written
                    || (row.is_some() && last_write.elapsed() >= Duration::from_secs(20))
                {
                    let same_show = row
                        .as_ref()
                        .zip(written_row.as_ref())
                        .is_some_and(|(a, b)| {
                            a.target_id == b.target_id && a.updated_at == b.updated_at
                        });
                    let result = match row.as_ref().filter(|_| same_show) {
                        Some(row) => sb.adjust_countdown(row),
                        None => sb.write_countdown(&device, row.as_ref()),
                    };
                    match result {
                        Ok(()) => {
                            last_write = Instant::now();
                            retry_secs = 1;
                            written = revision;
                            written_row = row;
                        }
                        Err(e) => {
                            eprintln!("countdown sync: {e}");
                            std::thread::sleep(Duration::from_secs(retry_secs));
                            retry_secs = (retry_secs * 2).min(60);
                        }
                    }
                }
            }
        });
        Self { state, skips }
    }

    pub fn update(&self, sb: &Supabase, row: Option<&Row>, poll: bool) {
        let (lock, wake) = &*self.state;
        let mut desired = lock.lock().unwrap_or_else(|e| e.into_inner());
        let key = |r: Option<&Row>| r.map(|r| (r.target_id.clone(), r.ends_at, r.updated_at));
        if key(desired.row.as_ref()) != key(row) {
            desired.row = row.cloned();
            desired.revision += 1;
        }
        desired.sb = sb.clone();
        desired.poll |= poll;
        wake.notify_one();
    }

    pub fn take_skip(&self) -> Option<Row> {
        self.skips.try_recv().ok()
    }
}

pub fn event(sb: &Supabase, device: &str, target: &WorkTarget, kind: &'static str) {
    let (sb, device, target) = (sb.clone(), device.to_owned(), target.clone());
    // The worker retains failed events in memory and retries with capped backoff.
    std::thread::spawn(move || {
        let mut retry = 1;
        loop {
            match sb.autofocus_event(&device, &target, kind) {
                Ok(()) => break,
                Err(e) => eprintln!("auto-focus event queued: {e}"),
            }
            std::thread::sleep(Duration::from_secs(retry));
            retry = (retry * 2).min(60);
        }
    });
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lifecycle_keeps_short_gaps_coalesces_deadlines_and_accepts_skewed_skips() {
        let now = DateTime::from_timestamp(1_800_000_000, 123_456_789).unwrap();
        let t = WorkTarget {
            id: "a".into(),
            ..WorkTarget::default()
        };
        let mut state = Lifecycle::default();
        state.observe("pc", Some((&t, 60)), now, true);
        let shown = state.row.clone().unwrap();
        assert_eq!(shown.updated_at.timestamp_subsec_nanos() % 1000, 0);
        state.observe(
            "pc",
            Some((&t, 60)),
            now + ChronoDuration::seconds(10),
            true,
        );
        assert_eq!(state.row.as_ref().unwrap().ends_at, shown.ends_at);
        state.observe(
            "pc",
            Some((&t, 60)),
            now + ChronoDuration::seconds(11),
            true,
        );
        assert_ne!(state.row.as_ref().unwrap().ends_at, shown.ends_at);
        state.observe("pc", None, now, true);
        state.observe("pc", None, now + ChronoDuration::seconds(90), true);
        assert!(state.row.is_some());
        state.observe("pc", None, now + ChronoDuration::seconds(91), true);
        assert!(state.row.is_none());
        let mut remote = shown.clone();
        remote.skip_requested_at = Some(now - ChronoDuration::seconds(1));
        assert!(remote.skipped(&shown));
        remote.skip_requested_at = Some(now + ChronoDuration::seconds(1));
        assert!(remote.skipped(&shown));
        state.observe("pc", Some((&t, 60)), now, true);
        state.observe("pc", None, now, false);
        assert!(state.row.is_none());
    }

    #[test]
    fn replacement_and_reshow_have_new_identity_and_old_skip_cannot_dismiss_them() {
        let now = DateTime::from_timestamp(1_800_000_000, 0).unwrap();
        let first = WorkTarget {
            id: "first".into(),
            ..WorkTarget::default()
        };
        let second = WorkTarget {
            id: "second".into(),
            ..WorkTarget::default()
        };
        let mut state = Lifecycle::default();
        state.observe("pc", Some((&first, 60)), now, true);
        let mut old = state.row.clone().unwrap();
        old.skip_requested_at = Some(now + ChronoDuration::seconds(2));
        state.observe(
            "pc",
            Some((&second, 60)),
            now + ChronoDuration::seconds(1),
            true,
        );
        assert_eq!(state.row.as_ref().unwrap().target_id, "second");
        assert!(!old.skipped(state.row.as_ref().unwrap()));
        state.clear();
        state.observe(
            "pc",
            Some((&first, 60)),
            now + ChronoDuration::seconds(3),
            true,
        );
        assert!(!old.skipped(state.row.as_ref().unwrap()));
    }
}
