use super::*;
use crate::overlay::{CountdownAction, CountdownInfo};
use std::cell::RefCell;
use winapi::shared::windef::POINT;
use winapi::um::processthreadsapi::GetCurrentProcessId;
use winapi::um::shellapi::{
    SHQueryUserNotificationState, QUNS_BUSY, QUNS_PRESENTATION_MODE, QUNS_QUIET_TIME,
    QUNS_RUNNING_D3D_FULL_SCREEN,
};
use winapi::um::winuser::{
    GetCapture, GetCursorPos, GetForegroundWindow, GetMonitorInfoW, GetWindowRect,
    GetWindowThreadProcessId, IsWindowVisible, MonitorFromWindow, ReleaseCapture, ScreenToClient,
    SetCapture, SetCursor, TrackMouseEvent, IDC_HAND, MA_NOACTIVATE, MONITORINFO,
    MONITOR_DEFAULTTONEAREST, TME_LEAVE, TRACKMOUSEEVENT, WM_CANCELMODE, WM_CAPTURECHANGED,
    WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MOUSEACTIVATE, WM_MOUSELEAVE, WM_MOUSEMOVE, WM_SETCURSOR,
};

pub(super) const WIDTH: i32 = 380;
pub(super) const HEIGHT: i32 = 128;
/// How long the foreground may point elsewhere (a transient popup, focus
/// handoff, a busy blip) before the card hides.
const MISMATCH_GRACE: Duration = Duration::from_millis(1000);

/// Window-thread UI state of the card.
#[derive(Default)]
struct Ui {
    hover: Option<CountdownAction>,
    pressed: Option<(CountdownInfo, CountdownAction)>,
    /// When the foreground/busy check first failed while the card was up.
    mismatch_since: Option<Instant>,
    /// What the card currently shows; repaint only when this changes.
    painted: Option<View>,
}
thread_local! { static UI: RefCell<Ui> = RefCell::new(Ui::default()); }

/// Everything the card renders, so a tick can tell whether a repaint is needed.
#[derive(Clone, PartialEq)]
struct View {
    clock: String,
    options: String,
    app_name: String,
    hover: Option<CountdownAction>,
}

/// Shared geometry for rendering and hit testing, in logical pixels.
fn buttons(scale: i32) -> [(RECT, CountdownAction); 3] {
    let rect = |left, right| RECT {
        left: left * scale / 100,
        top: 80 * scale / 100,
        right: right * scale / 100,
        bottom: 112 * scale / 100,
    };
    [
        (rect(16, 140), CountdownAction::StartNow),
        (rect(152, 280), CountdownAction::Dismiss),
        (
            RECT {
                left: 296 * scale / 100,
                top: 80 * scale / 100,
                right: 364 * scale / 100,
                bottom: 112 * scale / 100,
            },
            CountdownAction::Hide,
        ),
    ]
}
fn hit_test(x: i32, y: i32, scale: i32) -> Option<CountdownAction> {
    buttons(scale)
        .into_iter()
        .find_map(|(r, a)| (x >= r.left && x < r.right && y >= r.top && y < r.bottom).then_some(a))
}
unsafe fn under_cursor() -> Option<CountdownAction> {
    let mut point: POINT = std::mem::zeroed();
    if GetCursorPos(&mut point) == 0 || ScreenToClient(handle(&PROMPT), &mut point) == 0 {
        return None;
    }
    hit_test(point.x, point.y, px(100))
}
pub(super) unsafe fn message(msg: UINT, lparam: LPARAM) -> Option<LRESULT> {
    let hwnd = handle(&PROMPT);
    let hit = || {
        hit_test(
            lparam as u16 as i16 as i32,
            (lparam >> 16) as u16 as i16 as i32,
            px(100),
        )
    };
    match msg {
        WM_MOUSEACTIVATE => Some(MA_NOACTIVATE as LRESULT),
        WM_SETCURSOR if under_cursor().is_some() => {
            SetCursor(LoadCursorW(null_mut(), IDC_HAND));
            Some(1)
        }
        WM_MOUSEMOVE => {
            set_hover(hwnd, hit());
            let mut tracking = TRACKMOUSEEVENT {
                cbSize: std::mem::size_of::<TRACKMOUSEEVENT>() as u32,
                dwFlags: TME_LEAVE,
                hwndTrack: hwnd,
                dwHoverTime: 0,
            };
            TrackMouseEvent(&mut tracking);
            Some(0)
        }
        WM_MOUSELEAVE => {
            set_hover(hwnd, None);
            Some(0)
        }
        WM_CANCELMODE | WM_CAPTURECHANGED => {
            UI.with(|m| m.borrow_mut().pressed = None);
            Some(0)
        }
        WM_LBUTTONDOWN => {
            let pressed =
                hit().and_then(|a| state().countdown.as_ref().map(|c| (c.info.clone(), a)));
            UI.with(|m| m.borrow_mut().pressed = pressed);
            SetCapture(hwnd);
            Some(0)
        }
        WM_LBUTTONUP => {
            let pressed = UI.with(|m| m.borrow_mut().pressed.take());
            ReleaseCapture();
            if let Some((info, action)) = pressed.filter(|(_, a)| Some(*a) == hit()) {
                let mut s = state();
                if action == CountdownAction::Hide {
                    s.hidden_target = Some(info.target_id.clone());
                } else {
                    s.countdown_actions
                        .push_back((info.target_id.clone(), action));
                }
                if action != CountdownAction::Hide {
                    s.countdown = None;
                    s.monitor_window = 0;
                }
                drop(s);
                match action {
                    CountdownAction::StartNow => {
                        crate::overlay::banner("Starting focus…", "", Tone::Good)
                    }
                    CountdownAction::Dismiss => crate::overlay::banner(
                        "Skipped this time",
                        &crate::overlay::skip_text(&info.label),
                        Tone::Warn,
                    ),
                    CountdownAction::Hide => {
                        if let Some((_, _, remain)) = crate::overlay::pending() {
                            crate::overlay::banner(
                                &format!(
                                    "Hidden · focus still starts in {}:{:02} · skip from the tray",
                                    remain / 60,
                                    remain % 60
                                ),
                                "",
                                Tone::Warn,
                            );
                        }
                    }
                }
                ShowWindow(hwnd, SW_HIDE);
                super::tick();
                winapi::um::winuser::UpdateWindow(handle(&BANNER));
                crate::realtime::publish([crate::realtime::Event::CountdownAction]);
            }
            Some(0)
        }
        _ => None,
    }
}
/// Repaint on hover changes only; mouse moves within a button change nothing.
unsafe fn set_hover(hwnd: HWND, hover: Option<CountdownAction>) {
    let changed = UI.with(|m| std::mem::replace(&mut m.borrow_mut().hover, hover) != hover);
    if changed {
        InvalidateRect(hwnd, null(), 0);
    }
}
unsafe fn busy() -> bool {
    let mut status = 0;
    SHQueryUserNotificationState(&mut status) >= 0
        && matches!(
            status,
            QUNS_BUSY | QUNS_PRESENTATION_MODE | QUNS_QUIET_TIME | QUNS_RUNNING_D3D_FULL_SCREEN
        )
}
/// The sampled app is still in front: any window of the same process (a second
/// editor window, its dialogs and popups), or one of our windows (card, tray menu).
fn foreground_matches(foreground_pid: u32, own_process: bool, sampled_pid: u32) -> bool {
    own_process || (foreground_pid != 0 && foreground_pid == sampled_pid)
}
/// Hysteresis for the soft show conditions (foreground + not busy). A card that
/// is up stays up while hovered, and otherwise only hides once the mismatch has
/// lasted [MISMATCH_GRACE]. A hidden card only appears on a real match.
fn soft_gate(
    ok: bool,
    visible: bool,
    hovered: bool,
    since: Option<Instant>,
    now: Instant,
) -> (bool, Option<Instant>) {
    if ok || (visible && hovered) {
        return (true, None);
    }
    if !visible {
        return (false, None);
    }
    let since = since.unwrap_or(now);
    (
        now.saturating_duration_since(since) < MISMATCH_GRACE,
        Some(since),
    )
}
unsafe fn foreground_ok(sampled_pid: u32) -> bool {
    let foreground = GetForegroundWindow();
    let mut pid = 0;
    if foreground.is_null() || GetWindowThreadProcessId(foreground, &mut pid) == 0 {
        pid = 0;
    }
    let own = pid != 0 && pid == GetCurrentProcessId();
    foreground_matches(pid, own, sampled_pid) && !busy()
}
unsafe fn cursor_over(hwnd: HWND) -> bool {
    let mut point: POINT = std::mem::zeroed();
    let mut r: RECT = std::mem::zeroed();
    GetCursorPos(&mut point) != 0
        && GetWindowRect(hwnd, &mut r) != 0
        && point.x >= r.left
        && point.x < r.right
        && point.y >= r.top
        && point.y < r.bottom
}
unsafe fn hide(hwnd: HWND) {
    if IsWindowVisible(hwnd) != 0 {
        ShowWindow(hwnd, SW_HIDE);
    }
    UI.with(|m| *m.borrow_mut() = Ui::default());
    if GetCapture() == hwnd {
        ReleaseCapture();
    }
}
/// One-time banner when the countdown nears its end without the card ever shown.
fn warn_if_unseen() {
    let warning = {
        let mut s = state();
        let remain = s.countdown.as_ref().map(|c| {
            c.ends_at
                .saturating_duration_since(Instant::now())
                .as_secs()
        });
        let warn = remain.is_some_and(|r| r <= 30) && !s.prompt_seen && !s.suppressed_warned;
        if warn {
            s.suppressed_warned = true;
        }
        remain.filter(|_| warn)
    };
    if let Some(remain) = warning {
        crate::overlay::banner(
            &format!(
                "Auto-focus starts in {}:{:02} · skip from the tray",
                remain / 60,
                remain % 60
            ),
            "",
            Tone::Warn,
        );
    }
}
pub(super) unsafe fn tick() {
    let hwnd = handle(&PROMPT);
    warn_if_unseen();
    // Hard conditions hide at once; only the foreground/busy check is debounced.
    let sampled = {
        let s = state();
        if s.hud.is_some() || !s.countdown_actions.is_empty() {
            None
        } else {
            s.countdown
                .as_ref()
                .filter(|c| s.hidden_target.as_ref() != Some(&c.info.target_id))
                .map(|c| (c.info.foreground, c.info.pid))
        }
    };
    let Some((sampled, sampled_pid)) = sampled else {
        return hide(hwnd);
    };
    let visible = IsWindowVisible(hwnd) != 0;
    let hovered = visible && (cursor_over(hwnd) || UI.with(|m| m.borrow().pressed.is_some()));
    let since = UI.with(|m| m.borrow().mismatch_since);
    let (show, since) = soft_gate(
        foreground_ok(sampled_pid),
        visible,
        hovered,
        since,
        Instant::now(),
    );
    if !show {
        return hide(hwnd);
    }
    UI.with(|m| m.borrow_mut().mismatch_since = since);
    state().prompt_seen = true;
    place(hwnd, sampled as HWND);
    let view = current_view();
    let changed = UI.with(|m| {
        let mut m = m.borrow_mut();
        let changed = m.painted != view;
        m.painted = view;
        changed
    });
    if changed {
        InvalidateRect(hwnd, null(), 0);
    }
}
/// Bottom-right of the sampled app's monitor (not the current foreground's, which
/// may be our own tray window); moves/raises only when something changed.
unsafe fn place(hwnd: HWND, app: HWND) {
    let monitor = MonitorFromWindow(app, MONITOR_DEFAULTTONEAREST);
    let mut info: MONITORINFO = std::mem::zeroed();
    info.cbSize = std::mem::size_of::<MONITORINFO>() as u32;
    let work = if GetMonitorInfoW(monitor, &mut info) != 0 {
        info.rcWork
    } else {
        work_area()
    };
    let (w, h) = (px(WIDTH), px(HEIGHT));
    let (x, y) = (work.right - w - px(MARGIN), work.bottom - h - px(MARGIN));
    let mut current: RECT = std::mem::zeroed();
    GetWindowRect(hwnd, &mut current);
    if IsWindowVisible(hwnd) == 0
        || current.left != x
        || current.top != y
        || current.right - current.left != w
        || current.bottom - current.top != h
    {
        SetWindowPos(
            hwnd,
            HWND_TOPMOST,
            x,
            y,
            w,
            h,
            SWP_NOACTIVATE | SWP_SHOWWINDOW,
        );
    }
}
/// Whole seconds left, rounded up so the card never reads 0:00 early.
fn remaining_secs(ends_at: Instant, now: Instant) -> u64 {
    let left = ends_at.saturating_duration_since(now);
    left.as_secs() + u64::from(left.subsec_nanos() > 0)
}
fn current_view() -> Option<View> {
    let c = state().countdown.clone()?;
    let remain = remaining_secs(c.ends_at, Instant::now());
    let clock = if remain == 0 {
        "Starting…".to_string()
    } else {
        format!("Focus starts in {}:{:02}", remain / 60, remain % 60)
    };
    let options = format!(
        "{} min on {}{}{}",
        c.info.focus_min,
        c.info.label,
        if c.info.block_sites {
            " · blocks sites"
        } else {
            ""
        },
        if c.info.block_phone {
            " · locks phone too"
        } else {
            ""
        }
    );
    Some(View {
        clock,
        options,
        app_name: c.info.app_name,
        hover: UI.with(|m| m.borrow().hover),
    })
}
pub(super) unsafe fn paint(hdc: HDC, rc: &RECT) {
    let Some(view) = current_view() else {
        return;
    };
    fill(
        hdc,
        &RECT {
            left: 0,
            top: 0,
            right: px(ACCENT_W),
            bottom: rc.bottom,
        },
        GREEN,
    );
    let line = |top, bottom| RECT {
        left: px(16),
        top: px(top),
        right: rc.right - px(12),
        bottom: px(bottom),
    };
    text(hdc, "AUTO-FOCUS", line(2, 16), 9, FW_BOLD, GREEN, DT_LEFT);
    text(hdc, &view.clock, line(16, 40), 18, FW_BOLD, TEXT, DT_LEFT);
    text(
        hdc,
        &view.options,
        line(40, 58),
        11,
        FW_NORMAL,
        TEXT,
        DT_LEFT,
    );
    text(
        hdc,
        &format!("Counts while {} is in front", view.app_name),
        line(58, 78),
        10,
        FW_NORMAL,
        MUTED,
        DT_LEFT,
    );
    text(
        hdc,
        "Skip pauses auto-focus until you take a 15-min break",
        line(112, 128),
        9,
        FW_NORMAL,
        MUTED,
        DT_LEFT,
    );
    for (r, action) in buttons(px(100)) {
        let highlighted = view.hover == Some(action);
        let (label, color) = match action {
            CountdownAction::Hide => ("Hide", MUTED),
            CountdownAction::StartNow => {
                fill(
                    hdc,
                    &r,
                    if highlighted {
                        rgb(157, 245, 115)
                    } else {
                        GREEN
                    },
                );
                ("Start now", BG)
            }
            CountdownAction::Dismiss => {
                fill(hdc, &r, if highlighted { TEXT } else { MUTED });
                fill(
                    hdc,
                    &RECT {
                        left: r.left + px(1),
                        top: r.top + px(1),
                        right: r.right - px(1),
                        bottom: r.bottom - px(1),
                    },
                    if highlighted { rgb(43, 55, 47) } else { BG },
                );
                ("Skip this time", if highlighted { TEXT } else { MUTED })
            }
        };
        text(
            hdc,
            label,
            r,
            12,
            FW_SEMIBOLD,
            color,
            winapi::um::winuser::DT_CENTER | DT_VCENTER,
        );
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn button_hit_regions_scale_and_exclude_gap_and_edges() {
        for scale in [100, 150, 200] {
            let p = |v| v * scale / 100;
            assert!(hit_test(p(20), p(84), scale) == Some(CountdownAction::StartNow));
            assert!(hit_test(p(160), p(84), scale) == Some(CountdownAction::Dismiss));
            for (x, y) in [(145, 84), (140, 84), (20, 112), (15, 84), (20, 79)] {
                assert!(hit_test(p(x), p(y), scale).is_none());
            }
        }
    }
    #[test]
    fn foreground_matches_any_window_of_the_app_or_own_window_but_never_null() {
        assert!(foreground_matches(42, false, 42), "same app, any window");
        assert!(!foreground_matches(7, false, 42));
        assert!(foreground_matches(7, true, 42), "our card/tray in front");
        assert!(
            !foreground_matches(0, false, 0),
            "no foreground is no match"
        );
    }
    #[test]
    fn card_survives_hover_and_brief_mismatch_but_hides_after_grace() {
        let t0 = Instant::now();
        let ms = |v| t0 + Duration::from_millis(v);
        // A hidden card only appears on a real match.
        assert_eq!(soft_gate(false, false, true, None, t0), (false, None));
        assert_eq!(soft_gate(true, false, false, None, t0), (true, None));
        // Hovering keeps it up indefinitely.
        assert_eq!(
            soft_gate(false, true, true, Some(t0), ms(5000)),
            (true, None)
        );
        // A transient mismatch is absorbed; a persistent one hides it.
        let (show, since) = soft_gate(false, true, false, None, t0);
        assert!(show && since == Some(t0));
        assert!(soft_gate(false, true, false, since, ms(750)).0);
        assert!(!soft_gate(false, true, false, since, ms(1000)).0);
        // A match in between restarts the grace period.
        assert_eq!(soft_gate(true, true, false, since, ms(900)), (true, None));
    }
}
