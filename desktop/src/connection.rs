//! Network maintenance stays independent of offline enforcement and session sampling.
use crate::{config::Config, supabase::Supabase};
use std::time::{Duration, Instant};

pub(crate) fn start(mut cfg: Config, mut sb: Supabase, device: String) {
    std::thread::spawn(move || {
        let mut auth_due = Instant::now();
        let mut sync_due = Instant::now();
        let mut auth_backoff = 1;
        let mut sync_backoff = 5;
        let mut maintenance_due = Instant::now();
        loop {
            if Instant::now() >= auth_due {
                match crate::authed(&mut cfg) {
                    Ok(online) => {
                        if let Ok(token) = online.access_token() {
                            sb.set_access(token.clone());
                            crate::realtime::start(&cfg.supabase_url, &cfg.anon_key, &token);
                        }
                        auth_backoff = 1;
                        auth_due = Instant::now() + Duration::from_secs(25 * 60);
                        sync_due = Instant::now();
                        maintenance_due = Instant::now();
                    }
                    Err(e) => {
                        crate::log_line(&format!(
                            "auth retry (offline enforcement continues): {e:#}"
                        ));
                        auth_due = Instant::now() + Duration::from_secs(auth_backoff);
                        // Retry throughout logon and after the initial two-minute window.
                        auth_backoff = (auth_backoff * 2).min(30);
                    }
                }
            }
            if Instant::now() >= sync_due && sb.access_token().is_ok() {
                if Instant::now() >= maintenance_due {
                    let name = gethostname::gethostname().to_string_lossy().to_string();
                    let _ = sb.upsert_device(&device, &name);
                    let _ = crate::resolve_policy(&sb, &cfg);
                    maintenance_due = Instant::now() + Duration::from_secs(60);
                }
                match crate::focus::retry_outbox(&sb) {
                    Ok(()) => sync_backoff = 5,
                    Err(e) => {
                        crate::log_line(&format!("outbox retry: {e:#}"));
                        sync_backoff = (sync_backoff * 2).min(300);
                    }
                }
                sync_due = Instant::now() + Duration::from_secs(sync_backoff);
            }
            std::thread::sleep(Duration::from_secs(1));
        }
    });
}
