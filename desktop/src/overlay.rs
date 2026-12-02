//! On-screen focus overlays: a click-through mini timer in the top-right corner
//! and a translucent event banner just above the taskbar. They are the agent's
//! own windows, so Do Not Disturb / Focus Assist can't hide them (unlike toasts).
//!
//! Session code updates shared state from any thread via `phase` / `stats` /
//! `banner` / `clear_hud`. The windows live on the thread that runs the Win32
//! message pump — the tray loop for `run`, or `run_blocking` for `focus`.

#[cfg(not(windows))]
use anyhow::Result;
use std::collections::VecDeque;
use std::sync::{Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant};

const BANNER_SECS: u64 = 4;
pub const COUNTDOWN_SECS: i64 = 120;

#[derive(Clone)]
#[cfg_attr(not(windows), allow(dead_code))]
pub struct CountdownInfo {
    pub target_id: String,
    pub label: String,
    pub focus_min: i64,
    pub remaining_secs: i64,
    pub sampled_at: Instant,
    pub foreground: isize,
    /// Process of the sampled app: any of its windows in front keeps the card up.
    pub pid: u32,
    pub app_name: String,
    pub block_sites: bool,
    pub block_phone: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[cfg_attr(not(windows), allow(dead_code))]
pub enum CountdownAction {
    StartNow,
    Dismiss,
    Hide,
}

#[derive(Clone)]
#[cfg_attr(not(windows), allow(dead_code))]
struct Countdown {
    info: CountdownInfo,
    ends_at: Instant,
}

pub fn countdown(info: Option<CountdownInfo>) {
    let mut s = state();
    if info
        .as_ref()
        .is_some_and(|i| s.last_target.as_ref() != Some(&i.target_id))
    {
        s.last_target = info.as_ref().map(|i| i.target_id.clone());
        s.hidden_target = None;
        s.prompt_seen = false;
        s.suppressed_warned = false;
    }
    if let Some(i) = &info {
        s.monitor_window = i.foreground;
    }
    if info.is_none() {
        s.countdown_history = None;
        s.monitor_window = 0;
    }
    s.countdown = info.map(|info| {
        let proposed = info.sampled_at + Duration::from_secs(info.remaining_secs.max(0) as u64);
        let ends_at = countdown_deadline(s.countdown_history.as_ref(), &info, proposed);
        let countdown = Countdown { info, ends_at };
        s.countdown_history = Some(countdown.clone());
        countdown
    });
}

fn countdown_deadline(
    previous: Option<&Countdown>,
    info: &CountdownInfo,
    proposed: Instant,
) -> Instant {
    match previous {
        Some(c)
            if c.info.target_id == info.target_id
                && (c.ends_at.max(proposed) - c.ends_at.min(proposed))
                    <= Duration::from_secs(5) =>
        {
            c.ends_at.min(proposed)
        }
        _ => proposed,
    }
}

pub fn pending() -> Option<(String, String, i64)> {
    state().countdown.as_ref().map(|c| {
        (
            c.info.target_id.clone(),
            c.info.label.clone(),
            c.ends_at
                .saturating_duration_since(Instant::now())
                .as_secs() as i64,
        )
    })
}
pub fn skip_pending() {
    let mut s = state();
    if let Some(c) = s.countdown.take() {
        s.monitor_window = 0;
        s.countdown_actions
            .push_back((c.info.target_id, CountdownAction::Dismiss));
    }
    drop(s);
    crate::realtime::publish([crate::realtime::Event::CountdownAction]);
}
pub fn set_session(label: &str, seconds: i64) {
    let mut s = state();
    s.label = label.into();
    s.session_end = Some(Instant::now() + Duration::from_secs(seconds.max(0) as u64));
}
pub fn status() -> String {
    let s = state();
    if let Some(h) = &s.hud {
        return format!(
            "Focus: running · {} · {} min left",
            s.label,
            s.session_end
                .unwrap_or(h.phase_end)
                .saturating_duration_since(Instant::now())
                .as_secs()
                .div_ceil(60)
        );
    }
    if let Some(c) = &s.countdown {
        let secs = c
            .ends_at
            .saturating_duration_since(Instant::now())
            .as_secs();
        return format!(
            "Focus: none · Auto-focus: starting in {}:{:02} ({})",
            secs / 60,
            secs % 60,
            c.info.label
        );
    }
    "Focus: none".into()
}
pub fn minutes_left() -> u64 {
    let s = state();
    s.hud.as_ref().map_or(0, |h| {
        s.session_end
            .unwrap_or(h.phase_end)
            .saturating_duration_since(Instant::now())
            .as_secs()
            .div_ceil(60)
    })
}

pub fn reset_countdown() {
    let mut s = state();
    s.monitor_window = 0;
    s.countdown = None;
    s.countdown_history = None;
    s.last_target = None;
    s.hidden_target = None;
    s.prompt_seen = false;
    s.suppressed_warned = false;
}

pub fn take_countdown_action() -> Option<(String, CountdownAction)> {
    state().countdown_actions.pop_front()
}

pub fn skip_text(_label: &str) -> String {
    "Skip pauses auto-focus until you take a 15-min break".into()
}

/// Capture the foreground identity alongside an activity sample: the top-level
/// root owner, so the app's own popups, dialogs and tool windows (which become
/// the foreground HWND for a moment) still count as the same app window.
pub fn foreground_window() -> isize {
    #[cfg(windows)]
    {
        use winapi::um::winuser::{GetAncestor, GetForegroundWindow, GA_ROOTOWNER};
        // SAFETY: both calls accept any (even null or stale) window handle.
        unsafe { GetAncestor(GetForegroundWindow(), GA_ROOTOWNER) as isize }
    }
    #[cfg(not(windows))]
    {
        0
    }
}

/// Accent colour of a banner.
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Tone {
    Good,
    Warn,
    Bad,
}

#[derive(Clone)]
#[cfg_attr(not(windows), allow(dead_code))]
struct Hud {
    focus: bool,
    cycle: i64,
    cycles: i64,
    phase_end: Instant,
    productive_secs: i64,
    off_task_secs: i64,
}

#[derive(Clone)]
#[cfg_attr(not(windows), allow(dead_code))]
struct Banner {
    title: String,
    body: String,
    tone: Tone,
    until: Option<Instant>,
}

#[derive(Default)]
struct State {
    countdown: Option<Countdown>,
    countdown_history: Option<Countdown>,
    countdown_actions: VecDeque<(String, CountdownAction)>,
    hidden_target: Option<String>,
    last_target: Option<String>,
    pub monitor_window: isize,
    prompt_seen: bool,
    suppressed_warned: bool,
    label: String,
    session_end: Option<Instant>,
    hud: Option<Hud>,
    banner: Option<Banner>,
}

fn state() -> MutexGuard<'static, State> {
    static STATE: OnceLock<Mutex<State>> = OnceLock::new();
    STATE
        .get_or_init(|| Mutex::new(State::default()))
        .lock()
        .unwrap_or_else(|e| e.into_inner())
}

/// Show the corner timer for a focus (or break) phase lasting `secs`.
pub fn phase(focus: bool, cycle: i64, cycles: i64, secs: i64) {
    let mut s = state();
    let (productive_secs, off_task_secs) = s
        .hud
        .as_ref()
        .map_or((0, 0), |h| (h.productive_secs, h.off_task_secs));
    s.monitor_window = 0;
    s.countdown = None;
    s.countdown_history = None;
    s.countdown_actions.clear();
    s.hidden_target = None;
    s.last_target = None;
    if s.banner.as_ref().is_some_and(|b| b.until.is_none()) {
        s.banner = None;
    }
    s.hud = Some(Hud {
        focus,
        cycle,
        cycles,
        phase_end: Instant::now() + Duration::from_secs(secs.max(0) as u64),
        productive_secs,
        off_task_secs,
    });
}

/// Update the live productive / off-task totals shown on the corner timer.
pub fn stats(productive_secs: i64, off_task_secs: i64) {
    let mut s = state();
    if let Some(h) = s.hud.as_mut() {
        h.productive_secs = productive_secs;
        h.off_task_secs = off_task_secs;
    }
}

/// Hide the corner timer (session over).
pub fn clear_hud() {
    let mut s = state();
    s.monitor_window = 0;
    s.hud = None;
    s.session_end = None;
    s.countdown_actions.clear();
}

/// Pop a translucent banner above the taskbar for a few seconds.
pub fn banner(title: &str, body: &str, tone: Tone) {
    state().banner = Some(Banner {
        title: title.to_string(),
        body: body.to_string(),
        tone,
        until: if title == "Starting focus…" {
            None
        } else {
            Some(Instant::now() + Duration::from_secs(BANNER_SECS))
        },
    });
}

#[cfg(windows)]
pub use win::{init, run_blocking, set_dpi_aware};

/// No overlay off Windows.
#[cfg(not(windows))]
pub fn init() -> Result<()> {
    Ok(())
}

/// No DPI setup off Windows.
#[cfg(not(windows))]
pub fn set_dpi_aware() {}

/// Off Windows there is no pump to run; just run the work.
#[cfg(not(windows))]
pub fn run_blocking<F>(f: F) -> Result<()>
where
    F: FnOnce() -> Result<()> + Send + 'static,
{
    f()
}

#[cfg(windows)]
mod win;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deadline_absorbs_only_jitter_and_moves_after_a_pause() {
        let sampled_at = Instant::now();
        let mut info = CountdownInfo {
            target_id: "code".into(),
            label: "Project".into(),
            focus_min: 25,
            remaining_secs: 120,
            sampled_at,
            foreground: 1,
            pid: 1,
            app_name: "VS Code".into(),
            block_sites: true,
            block_phone: false,
        };
        let initial = sampled_at + Duration::from_secs(120);
        let previous = Countdown {
            info: info.clone(),
            ends_at: initial,
        };
        // Jitter is absorbed, but a sixty-second pause moves the deadline later.
        info.sampled_at += Duration::from_secs(5);
        info.remaining_secs = 115;
        assert_eq!(
            countdown_deadline(Some(&previous), &info, initial + Duration::from_secs(2)),
            initial
        );
        info.sampled_at += Duration::from_secs(60);
        let resumed = info.sampled_at + Duration::from_secs(115);
        assert_eq!(
            countdown_deadline(Some(&previous), &info, resumed),
            initial + Duration::from_secs(60)
        );
        // A real defer is allowed to move the deadline later.
        info.remaining_secs = 150;
        let deferred = info.sampled_at + Duration::from_secs(150);
        assert_eq!(
            countdown_deadline(Some(&previous), &info, deferred),
            deferred
        );
        info.target_id = "other".into();
        assert_eq!(
            countdown_deadline(Some(&previous), &info, deferred),
            deferred
        );
    }
}
