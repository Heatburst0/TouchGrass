//! System-tray control surface for the hidden `run` watcher (Windows only).
//! Shows a tray icon with Status / Stop, while the schedule + live-session watch
//! loop runs on a background thread.

use crate::config::Config;
use anyhow::Result;
use std::panic::AssertUnwindSafe;
use std::thread;
use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIconBuilder};
use winapi::um::processthreadsapi::GetCurrentThreadId;
use winapi::um::winuser::{
    DispatchMessageW, GetMessageW, KillTimer, PostThreadMessageW, SetTimer, TranslateMessage, MSG,
    WM_QUIT,
};

/// Run the watch loop in the background and own the tray + Windows message pump.
pub fn run(cfg: Config) -> Result<()> {
    let email = cfg
        .email
        .clone()
        .unwrap_or_else(|| "(not signed in)".into());

    // Build the tray first so a build failure doesn't strand a running watch thread.
    let status = MenuItem::new("Show status", true, None);
    let end_focus = MenuItem::new("No focus session running", false, None);
    let skip = MenuItem::new("Skip auto-focus", false, None);
    let stop = MenuItem::new("Stop agent", true, None);
    let menu = Menu::new();
    menu.append_items(&[
        &MenuItem::new("TouchGrass focus agent", false, None),
        &PredefinedMenuItem::separator(),
        &status,
        &end_focus,
        &skip,
        &stop,
    ])?;

    let tray = TrayIconBuilder::new()
        .with_tooltip("TouchGrass focus agent")
        .with_menu(Box::new(menu))
        .with_icon(make_icon())
        .build()?;

    // On-screen timer + banners share this thread's message pump.
    if let Err(e) = crate::overlay::init() {
        eprintln!("overlay unavailable: {e}");
    }

    // The watch loop runs on a background thread. If it ever returns an error or
    // panics, clean up the hosts block, tell the user, and ask the pump to quit —
    // otherwise a dead thread would leave the tray saying "Running" forever.
    // SAFETY: GetCurrentThreadId has no preconditions and returns this thread's id.
    let main_tid = unsafe { GetCurrentThreadId() };
    let mut watch_cfg = cfg;
    thread::spawn(move || {
        let result =
            std::panic::catch_unwind(AssertUnwindSafe(|| crate::schedule::watch(&mut watch_cfg)));
        crate::hosts::clear();
        let msg = match result {
            Ok(Ok(())) => "Agent stopped.".to_string(),
            Ok(Err(e)) => format!("Agent error: {e}"),
            Err(_) => "Agent crashed.".to_string(),
        };
        crate::notify::toast("TouchGrass agent stopped", &msg);
        // SAFETY: posting WM_QUIT to the main thread's message queue is always valid.
        unsafe { PostThreadMessageW(main_tid, WM_QUIT, 0, 0) };
    });

    // SAFETY: a thread timer needs no window; the message pump owns its lifetime.
    let timer = unsafe { SetTimer(std::ptr::null_mut(), 0, 250, None) };
    let end_focus_id = end_focus.id().clone();
    let skip_id = skip.id().clone();
    let status_id = status.id().clone();
    let stop_id = stop.id().clone();
    let menu_rx = MenuEvent::receiver();

    let (answers_tx, answers_rx) = std::sync::mpsc::channel::<(String, bool)>();
    let mut confirming = false;
    let mut stop_requested = false;
    let mut msg: MSG = unsafe { std::mem::zeroed() };
    loop {
        // SAFETY: `msg` is a valid MSG; a null HWND requests all messages for this
        // thread; the pump runs on the thread that created the tray window.
        let ret = unsafe { GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) };
        if ret <= 0 {
            break; // 0 = WM_QUIT, -1 = error
        }
        // SAFETY: `msg` was just filled by a successful GetMessageW.
        unsafe {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        let running = crate::focus::is_running();
        while let Ok((id, yes)) = answers_rx.try_recv() {
            confirming = false;
            if yes {
                crate::focus::request_end(&id);
            }
        }
        let strict = crate::focus::strict_session();
        end_focus.set_enabled(running && !strict && !confirming);
        end_focus.set_text(if running && strict {
            "Strict session · can't end early".into()
        } else if running {
            format!(
                "End focus early · {} min left",
                crate::overlay::minutes_left()
            )
        } else {
            "No focus session running".into()
        });
        skip.set_enabled(crate::overlay::pending().is_some());
        while let Ok(event) = menu_rx.try_recv() {
            if event.id == stop_id {
                stop_requested = true;
                break;
            } else if event.id == end_focus_id {
                if confirming || crate::focus::strict_session() {
                    continue;
                }
                let Some(id) = crate::focus::session_id() else {
                    continue;
                };
                confirming = true;
                let tx = answers_tx.clone();
                thread::spawn(move || {
                    let body = format!(
                        "End focus now? {} min left. This counts as ended early on all devices.",
                        crate::overlay::minutes_left()
                    );
                    let wide = |s: &str| {
                        s.encode_utf16()
                            .chain(std::iter::once(0))
                            .collect::<Vec<_>>()
                    };
                    let answer = unsafe {
                        winapi::um::winuser::MessageBoxW(
                            std::ptr::null_mut(),
                            wide(&body).as_ptr(),
                            wide("End focus early…").as_ptr(),
                            winapi::um::winuser::MB_SETFOREGROUND
                                | winapi::um::winuser::MB_TOPMOST
                                | winapi::um::winuser::MB_YESNO
                                | winapi::um::winuser::MB_ICONQUESTION
                                | winapi::um::winuser::MB_DEFBUTTON2,
                        )
                    };
                    let _ = tx.send((id, answer == winapi::um::winuser::IDYES));
                });
            } else if event.id == skip_id {
                crate::overlay::skip_pending();
            } else if event.id == status_id {
                crate::overlay::banner(
                    "TouchGrass agent is running",
                    &format!("{} · Signed in as {email}", crate::overlay::status()),
                    crate::overlay::Tone::Good,
                );
            }
        }
        if stop_requested {
            break;
        }
    }

    // SAFETY: this timer was created on the current thread.
    unsafe { KillTimer(std::ptr::null_mut(), timer) };
    crate::hosts::clear();
    drop(tray); // remove the tray icon now rather than leaving a ghost
    if stop_requested {
        std::process::exit(0);
    }
    Ok(())
}

/// A simple solid grass-green 32×32 icon so we don't have to ship an .ico.
fn make_icon() -> Icon {
    let size: u32 = 32;
    let mut rgba = Vec::with_capacity((size * size * 4) as usize);
    for _ in 0..(size * size) {
        rgba.extend_from_slice(&[0x7B, 0xE0, 0x4A, 0xFF]); // grass green, opaque
    }
    Icon::from_rgba(rgba, size, size).expect("valid icon")
}
