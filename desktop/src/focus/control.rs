use crate::realtime::{self, Event};
use std::sync::Mutex;
struct Running {
    id: String,
    strict: bool,
    end: bool,
}
static SESSION: Mutex<Option<Running>> = Mutex::new(None);
pub(super) fn start(id: String, strict: bool) {
    *SESSION.lock().unwrap_or_else(|e| e.into_inner()) = Some(Running {
        id,
        strict,
        end: false,
    });
}
pub(super) fn finish() {
    *SESSION.lock().unwrap_or_else(|e| e.into_inner()) = None;
}
pub fn session_id() -> Option<String> {
    SESSION
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .map(|s| s.id.clone())
}
pub fn is_running() -> bool {
    session_id().is_some()
}
pub fn strict_session() -> bool {
    SESSION
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .is_some_and(|s| s.strict)
}
pub(super) fn end_requested() -> bool {
    SESSION
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
        .is_some_and(|s| s.end)
}
fn can_end(strict: bool, current: &str, expected: &str) -> bool {
    !strict && current == expected
}
pub fn request_end(expected: &str) {
    let mut state = SESSION.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(s) = state
        .as_mut()
        .filter(|s| can_end(s.strict, &s.id, expected))
    {
        s.end = true;
        realtime::publish([Event::EndFocus]);
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn strict_and_replaced_sessions_refuse_end() {
        assert!(can_end(false, "a", "a"));
        assert!(!can_end(true, "a", "a"));
        assert!(!can_end(false, "b", "a"));
    }
}
