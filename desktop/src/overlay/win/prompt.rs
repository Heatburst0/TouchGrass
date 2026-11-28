use super::*;
use crate::overlay::CountdownAction;
use std::cell::RefCell;
use winapi::shared::windef::POINT;
use winapi::um::shellapi::{
    SHQueryUserNotificationState, QUNS_BUSY, QUNS_PRESENTATION_MODE, QUNS_QUIET_TIME,
    QUNS_RUNNING_D3D_FULL_SCREEN,
};
use winapi::um::winuser::{
    GetCursorPos, GetForegroundWindow, GetMonitorInfoW, GetWindowRect, IsWindowVisible,
    MonitorFromWindow, ReleaseCapture, ScreenToClient, SetCapture, SetCursor, TrackMouseEvent,
    IDC_HAND, MA_NOACTIVATE, MONITORINFO, MONITOR_DEFAULTTONEAREST, TME_LEAVE, TRACKMOUSEEVENT,
    WM_CANCELMODE, WM_CAPTURECHANGED, WM_LBUTTONDOWN, WM_LBUTTONUP, WM_MOUSEACTIVATE,
    WM_MOUSELEAVE, WM_MOUSEMOVE, WM_SETCURSOR,
};

pub(super) const WIDTH: i32 = 380;
pub(super) const HEIGHT: i32 = 128;

#[derive(Default)]
struct Mouse {
    hover: Option<CountdownAction>,
    pressed: Option<(crate::overlay::CountdownInfo, CountdownAction)>,
}
thread_local! { static MOUSE: RefCell<Mouse> = RefCell::new(Mouse::default()); }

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
            MOUSE.with(|m| m.borrow_mut().hover = hit());
            let mut tracking = TRACKMOUSEEVENT {
                cbSize: std::mem::size_of::<TRACKMOUSEEVENT>() as u32,
                dwFlags: TME_LEAVE,
                hwndTrack: hwnd,
                dwHoverTime: 0,
            };
            TrackMouseEvent(&mut tracking);
            InvalidateRect(hwnd, null(), 0);
            Some(0)
        }
        WM_MOUSELEAVE => {
            MOUSE.with(|m| m.borrow_mut().hover = None);
            InvalidateRect(hwnd, null(), 0);
            Some(0)
        }
        WM_CANCELMODE | WM_CAPTURECHANGED => {
            MOUSE.with(|m| m.borrow_mut().pressed = None);
            Some(0)
        }
        WM_LBUTTONDOWN => {
            let pressed =
                hit().and_then(|a| state().countdown.as_ref().map(|c| (c.info.clone(), a)));
            MOUSE.with(|m| m.borrow_mut().pressed = pressed);
            SetCapture(hwnd);
            Some(0)
        }
        WM_LBUTTONUP => {
            let pressed = MOUSE.with(|m| m.borrow_mut().pressed.take());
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
unsafe fn busy() -> bool {
    let mut status = 0;
    SHQueryUserNotificationState(&mut status) >= 0
        && matches!(
            status,
            QUNS_BUSY | QUNS_RUNNING_D3D_FULL_SCREEN | QUNS_PRESENTATION_MODE | QUNS_QUIET_TIME
        )
}
pub(super) unsafe fn tick() {
    let hwnd = handle(&PROMPT);
    let foreground = GetForegroundWindow();
    let warning = {
        let mut s = state();
        let warn = s.countdown.as_ref().is_some_and(|c| {
            c.ends_at
                .saturating_duration_since(Instant::now())
                .as_secs()
                <= 30
        }) && !s.prompt_seen
            && !s.suppressed_warned;
        if warn {
            s.suppressed_warned = true;
        }
        warn.then(|| {
            s.countdown.as_ref().map_or(0, |c| {
                c.ends_at
                    .saturating_duration_since(Instant::now())
                    .as_secs()
            })
        })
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
    let show = {
        let s = state();
        s.hud.is_none()
            && s.countdown.as_ref().is_some_and(|c| {
                s.hidden_target.as_ref() != Some(&c.info.target_id)
                    && (foreground == hwnd || foreground as isize == c.info.foreground)
                    && s.countdown_actions.is_empty()
            })
    } && !busy();
    if !show {
        if IsWindowVisible(hwnd) != 0 {
            ShowWindow(hwnd, SW_HIDE);
            MOUSE.with(|m| *m.borrow_mut() = Mouse::default());
            ReleaseCapture();
        }
        return;
    }
    state().prompt_seen = true;
    let monitor = MonitorFromWindow(foreground, MONITOR_DEFAULTTONEAREST);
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
    InvalidateRect(hwnd, null(), 0);
}
pub(super) unsafe fn paint(hdc: HDC, rc: &RECT) {
    let Some(c) = state().countdown.clone() else {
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
    let duration = c.ends_at.saturating_duration_since(Instant::now());
    let remain = duration.as_secs() + u64::from(duration.subsec_nanos() > 0);
    let clock = if remain == 0 {
        "Starting…".to_string()
    } else {
        format!("Focus starts in {}:{:02}", remain / 60, remain % 60)
    };
    text(hdc, &clock, line(16, 40), 18, FW_BOLD, TEXT, DT_LEFT);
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
    text(hdc, &options, line(40, 58), 11, FW_NORMAL, TEXT, DT_LEFT);
    text(
        hdc,
        &format!("Counts while {} is in front", c.info.app_name),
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
    let hover = MOUSE.with(|m| m.borrow().hover);
    for (r, action) in buttons(px(100)) {
        let highlighted = hover == Some(action);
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
}
