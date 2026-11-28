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
    pub app_name: String,
    pub block_sites: bool,
    pub block_phone: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
#[cfg_attr(not(windows), allow(dead_code))]
pub enum CountdownAction {
    StartNow,
    Dismiss,
}

#[derive(Clone)]
#[cfg_attr(not(windows), allow(dead_code))]
struct Countdown {
    info: CountdownInfo,
    ends_at: Instant,
}

pub fn countdown(info: Option<CountdownInfo>) {
    let mut s = state();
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
                && info.remaining_secs <= c.info.remaining_secs =>
        {
            c.ends_at.min(proposed)
        }
        _ => proposed,
    }
}

pub fn take_countdown_action() -> Option<(String, CountdownAction)> {
    state().countdown_actions.pop_front()
}

pub fn skip_text(label: &str) -> String {
    format!("Skipped \u{2014} auto-focus comes back after 15 min away from {label}")
}

/// Capture the foreground identity alongside an activity sample.
pub fn foreground_window() -> isize {
    #[cfg(windows)]
    {
        unsafe { winapi::um::winuser::GetForegroundWindow() as isize }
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
    until: Instant,
}

#[derive(Default)]
struct State {
    countdown: Option<Countdown>,
    countdown_history: Option<Countdown>,
    countdown_actions: VecDeque<(String, CountdownAction)>,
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
    s.countdown = None;
    s.countdown_history = None;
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
    state().hud = None;
}

/// Pop a translucent banner above the taskbar for a few seconds.
pub fn banner(title: &str, body: &str, tone: Tone) {
    state().banner = Some(Banner {
        title: title.to_string(),
        body: body.to_string(),
        tone,
        until: Instant::now() + Duration::from_secs(BANNER_SECS),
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
    fn delayed_samples_cannot_extend_deadline_until_remaining_increases() {
        let sampled_at = Instant::now();
        let mut info = CountdownInfo {
            target_id: "code".into(),
            label: "Project".into(),
            focus_min: 25,
            remaining_secs: 120,
            sampled_at,
            foreground: 1,
            app_name: "VS Code".into(),
            block_sites: true,
            block_phone: false,
        };
        let initial = sampled_at + Duration::from_secs(120);
        let previous = Countdown {
            info: info.clone(),
            ends_at: initial,
        };
        // A slow network response must not restart or extend the countdown.
        info.sampled_at += Duration::from_secs(30);
        for remaining in [120, 115] {
            info.remaining_secs = remaining;
            let proposed = info.sampled_at + Duration::from_secs(remaining as u64);
            assert_eq!(
                countdown_deadline(Some(&previous), &info, proposed),
                initial
            );
        }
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
