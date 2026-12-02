use active_win_pos_rs::get_active_window;
use device_query::{DeviceQuery, DeviceState};
use std::time::{Duration, Instant};

/// How long after the last keyboard/mouse input an open app still counts as being
/// worked in (reading code, thinking). Past this, the laptop is treated as left alone.
pub const IDLE_CUTOFF: Duration = Duration::from_secs(10 * 60);

/// Foreground window metadata. Titles are used locally to parse project names.
#[derive(Default)]
pub struct WindowInfo {
    pub app: String,
    pub original_app: String,
    pub pid: u64,
    pub title: String,
}

/// Samples input *activity* (not contents) and the active window's app.
pub struct Tracker {
    device: DeviceState,
    last_mouse: (i32, i32),
    last_keys: usize,
    last_input: Option<Instant>,
}

impl Tracker {
    pub fn new() -> Self {
        let device = DeviceState::new();
        let mouse = device.get_mouse();
        let keys = device.get_keys().len();
        Tracker {
            last_mouse: mouse.coords,
            last_keys: keys,
            device,
            last_input: None,
        }
    }

    /// True if keyboard or mouse input happened since the previous call. We record
    /// only that input occurred (mouse moved / keys held), never which keys.
    pub fn sample_active(&mut self) -> bool {
        let mouse = self.device.get_mouse();
        let keys = self.device.get_keys();
        let moved = mouse.coords != self.last_mouse;
        let typed = !keys.is_empty() || keys.len() != self.last_keys;
        self.last_mouse = mouse.coords;
        self.last_keys = keys.len();
        if moved || typed {
            self.last_input = Some(Instant::now());
        }
        moved || typed
    }

    /// Whether the foreground app counts as open-and-in-use right now: some input within
    /// [IDLE_CUTOFF]. Quotas and auto-focus count this (time an app is open in front of
    /// you), not only seconds with keystrokes. Call after [Self::sample_active].
    pub fn engaged(&self) -> bool {
        engaged_at(self.last_input, Instant::now())
    }

    /// The active window's app name (lowercased) and its process id; ("", 0) if
    /// it can't be read.
    #[allow(dead_code)] // compatibility API; sampling now also needs the title
    pub fn active_window(&self) -> (String, u64) {
        let window = self.active_window_info();
        (window.app, window.pid)
    }

    /// Read the foreground window, or empty metadata when it is unavailable.
    pub fn active_window_info(&self) -> WindowInfo {
        match get_active_window() {
            Ok(w) => WindowInfo {
                app: w.app_name.to_lowercase(),
                original_app: w.app_name,
                pid: w.process_id,
                title: w.title,
            },
            Err(_) => WindowInfo::default(),
        }
    }
}

impl WindowInfo {
    /// The agent's own windows (countdown card, tray menu) are never the app being
    /// worked in; samples of them must not count as a switch away from it.
    pub fn is_own_process(&self) -> bool {
        self.pid != 0 && self.pid == u64::from(std::process::id())
    }

    pub fn display_name(&self) -> String {
        if !self.original_app.trim().is_empty() {
            return self.original_app.clone();
        }
        self.app
            .split_whitespace()
            .map(|word| {
                let mut chars = word.chars();
                match chars.next() {
                    Some(first) => first.to_uppercase().collect::<String>() + chars.as_str(),
                    None => String::new(),
                }
            })
            .collect::<Vec<_>>()
            .join(" ")
    }
}

/// Pure rule behind [Tracker::engaged].
fn engaged_at(last_input: Option<Instant>, now: Instant) -> bool {
    last_input.is_some_and(|at| now.saturating_duration_since(at) <= IDLE_CUTOFF)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn open_app_counts_while_reading_but_not_once_left_alone() {
        let t0 = Instant::now();
        assert!(!engaged_at(None, t0), "no input yet: not engaged");
        assert!(
            engaged_at(Some(t0), t0 + Duration::from_secs(3 * 60)),
            "reading without typing still counts"
        );
        assert!(engaged_at(Some(t0), t0 + IDLE_CUTOFF));
        assert!(
            !engaged_at(Some(t0), t0 + IDLE_CUTOFF + Duration::from_secs(1)),
            "walked away"
        );
    }

    #[test]
    fn display_name_preserves_branding_without_changing_the_match_key() {
        let mut window = WindowInfo {
            app: "intellij idea".to_string(),
            original_app: "IntelliJ IDEA".to_string(),
            ..WindowInfo::default()
        };
        assert_eq!(window.display_name(), "IntelliJ IDEA");
        assert_eq!(window.app, "intellij idea");
        window.original_app.clear();
        assert_eq!(window.display_name(), "Intellij Idea");
    }
}
