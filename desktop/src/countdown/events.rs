use crate::supabase::{Supabase, WorkTarget};
use std::sync::{mpsc, OnceLock};
use std::time::{Duration, Instant};
struct Event {
    sb: Supabase,
    device: String,
    target: WorkTarget,
    kind: &'static str,
    id: String,
    attempts: u8,
    due: Instant,
}
/// 401 is retryable: an expired access token is refreshed before the next attempt.
fn retry(status: Option<u16>, attempts: u8) -> bool {
    attempts < 10
        && !status.is_some_and(|s| (400..500).contains(&s) && ![401, 408, 429].contains(&s))
}
pub fn event(sb: &Supabase, device: &str, target: &WorkTarget, kind: &'static str) {
    static QUEUE: OnceLock<mpsc::Sender<Event>> = OnceLock::new();
    let tx = QUEUE.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<Event>();
        std::thread::spawn(move || {
            let mut pending = Vec::<Event>::new();
            loop {
                let timeout = pending
                    .iter()
                    .map(|e| e.due.saturating_duration_since(Instant::now()))
                    .min()
                    .unwrap_or(Duration::from_secs(60));
                match rx.recv_timeout(timeout) {
                    Ok(event) => pending.push(event),
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                }
                let Some(index) = pending.iter().position(|e| e.due <= Instant::now()) else {
                    continue;
                };
                let mut e = pending.swap_remove(index);
                e.attempts += 1;
                if let Err(error) = e.sb.autofocus_event(&e.device, &e.target, e.kind, &e.id) {
                    let status = error
                        .downcast_ref::<reqwest::Error>()
                        .and_then(|e| e.status())
                        .map(|s| s.as_u16());
                    if retry(status, e.attempts) {
                        e.due = Instant::now() + Duration::from_secs((1u64 << e.attempts).min(60));
                        pending.push(e);
                    } else {
                        eprintln!("auto-focus event abandoned: {error}");
                    }
                }
            }
        });
        tx
    });
    let _ = tx.send(Event {
        sb: sb.clone(),
        device: device.into(),
        target: target.clone(),
        kind,
        id: uuid::Uuid::new_v4().to_string(),
        attempts: 0,
        due: Instant::now(),
    });
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn permanent_errors_and_attempt_limit_stop_retries() {
        for status in [400, 403, 404, 409, 422] {
            assert!(!retry(Some(status), 1));
        }
        for status in [None, Some(401), Some(408), Some(429), Some(500), Some(503)] {
            assert!(retry(status, 9));
            assert!(!retry(status, 10));
        }
    }
}
