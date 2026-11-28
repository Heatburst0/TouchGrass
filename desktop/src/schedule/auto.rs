use super::*;

pub(crate) fn target_label(target: &WorkTarget) -> String {
    target
        .project
        .as_deref()
        .filter(|p| !p.trim().is_empty())
        .unwrap_or(&target.label)
        .to_string()
}

pub(super) fn countdown_target<'a>(
    id: &str,
    ready: bool,
    targets: &'a [WorkTarget],
    autofocus: &AutoFocus,
) -> std::result::Result<&'a WorkTarget, &'static str> {
    let target = targets
        .iter()
        .find(|t| t.id == id)
        .ok_or("Auto-focus was turned off on your phone")?;
    if !target.enabled || !target.auto_focus {
        return Err("Auto-focus was turned off on your phone");
    }
    if !autofocus.armed(id) {
        return Err("Already started or skipped");
    }
    if !ready {
        return Err("A focus session is already running");
    }
    Ok(target)
}

pub(super) fn pending_start_action(
    target: &str,
    actions: impl IntoIterator<Item = (String, overlay::CountdownAction)>,
) -> Option<overlay::CountdownAction> {
    use overlay::CountdownAction::{Dismiss, Hide};
    actions.into_iter().fold(None, |chosen, (id, action)| {
        if id != target || action == Hide || chosen == Some(Dismiss) {
            chosen
        } else {
            Some(action)
        }
    })
}

pub(super) fn start_auto_session(
    sb: &crate::supabase::Supabase,
    device_id: &str,
    target: &WorkTarget,
    policy: &Policy,
    autofocus: &mut AutoFocus,
    mut natural: bool,
    clear_countdown: impl FnOnce(),
) -> bool {
    overlay::banner("Starting focus…", "", overlay::Tone::Good);
    // Only a confirmed live session defers; offline laptops enforce locally.
    match sb.get_active_session() {
        Ok(Some(a)) if a.is_live(Utc::now()) => {
            autofocus.defer(&target.id);
            overlay::banner(
                "A focus session is already running",
                "",
                overlay::Tone::Warn,
            );
            clear_countdown();
            return false;
        }
        Err(e) => {
            crate::log_line(&format!(
                "auto-focus live session check failed; starting locally: {e:#}"
            ));
        }
        _ => {}
    }
    // A mouse release during the preflight must still beat the natural start.
    let late_action = pending_start_action(
        &target.id,
        std::iter::from_fn(overlay::take_countdown_action),
    );
    if late_action == Some(overlay::CountdownAction::StartNow) {
        natural = false;
    }
    if late_action == Some(overlay::CountdownAction::Dismiss) {
        autofocus.dismiss(&target.id);
        crate::countdown::event(sb, device_id, target, "skipped");
        overlay::banner(
            "Skipped this time",
            &overlay::skip_text(&target_label(target)),
            overlay::Tone::Warn,
        );
        clear_countdown();
        return false;
    }
    overlay::countdown(None);
    crate::log_line(&format!("auto-focus started: {}", target.label));
    let mut scfg = auto_session_config(target, policy);
    if natural {
        scfg.auto_threshold_min = Some(target.auto_focus_after_min.max(1));
    }
    if let Err(e) = crate::focus::run_session_started(sb, device_id, &scfg, true, || {
        clear_countdown();
        crate::countdown::event(
            sb,
            device_id,
            target,
            if natural {
                "auto_started"
            } else {
                "started_now"
            },
        );
    }) {
        eprintln!("auto-focus session failed: {e}");
    }
    true
}

/// Auto-focus uses the desktop policy and optionally broadcasts to the phone.
pub(super) fn auto_session_config(target: &WorkTarget, policy: &Policy) -> SessionConfig {
    SessionConfig {
        strict: false,
        remote_start: None,
        focus_min: target.focus_min.clamp(5, 240),
        break_min: 0,
        cycles: 1,
        allowed_apps: policy.allowed_apps.clone(),
        blocked_apps: policy.blocked_apps.clone(),
        force_quit_apps: policy.force_quit_apps.clone(),
        blocked_sites: policy.blocked_sites.clone(),
        block_sites: target.block_sites,
        watch_remote_stop: true,
        broadcast: target.block_phone,
        label: Some(target_label(target)),
        source: Some("AUTO".into()),
        auto_threshold_min: None,
    }
}
