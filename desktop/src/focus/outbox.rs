use super::resume::{atomic_write, ResumeState};
use crate::{
    config::Config,
    supabase::{RemoteFocusSession, Supabase},
};
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, HashSet},
    fs,
    sync::{Mutex, OnceLock},
};

#[derive(Clone, Serialize, Deserialize)]
struct Pending {
    user_id: Option<String>,
    record: RemoteFocusSession,
    clear_shared: bool,
    remote_start: bool,
}

fn memory() -> &'static Mutex<HashMap<String, Pending>> {
    static MEMORY: OnceLock<Mutex<HashMap<String, Pending>>> = OnceLock::new();
    MEMORY.get_or_init(Mutex::default)
}

impl Pending {
    fn from_state(state: &ResumeState) -> Result<Self> {
        Ok(Self {
            user_id: state.user_id.clone(),
            record: state
                .terminal
                .as_ref()
                .context("missing final record")?
                .clone(),
            clear_shared: state.clear_shared,
            remote_start: state.config.remote_start.is_some(),
        })
    }

    fn belongs_to(&self, user: &str) -> bool {
        self.user_id.as_deref() == Some(user)
    }

    fn persist(&self) -> Result<()> {
        atomic_write(&format!("outbox/{}.json", self.record.id), self)
    }
}

pub(super) fn enqueue(state: &ResumeState) -> Result<()> {
    let pending = Pending::from_state(state)?;
    let mut memory = memory().lock().unwrap_or_else(|e| e.into_inner());
    if let Err(e) = pending.persist() {
        crate::log_line(&format!(
            "outbox disk write failed; retaining in memory: {e:#}"
        ));
        memory.insert(pending.record.id.clone(), pending);
    }
    Ok(())
}

pub(crate) fn retry(sb: &Supabase) -> Result<()> {
    let user = sb.current_user_id()?;
    let mut failure = None;
    {
        let mut memory = memory().lock().unwrap_or_else(|e| e.into_inner());
        memory.retain(|_, pending| match pending.persist() {
            Ok(()) => false,
            Err(e) => {
                failure = Some(e);
                true
            }
        });
    }
    let dir = Config::dir()?.join("outbox");
    if !dir.exists() {
        return failure.map_or(Ok(()), Err);
    }
    for entry in fs::read_dir(dir)? {
        let path = entry?.path();
        if path.extension().is_none_or(|ext| ext != "json") {
            continue;
        }
        // A bad or failed record must not starve later records in the directory.
        let result = (|| -> Result<()> {
            let pending: Pending = serde_json::from_str(&fs::read_to_string(&path)?)?;
            if !pending.belongs_to(&user) {
                return Ok(());
            }
            sb.insert_focus_session(&pending.record)?;
            if pending.clear_shared {
                sb.clear_active_session(
                    &pending.record.started_at,
                    (!pending.remote_start).then_some(pending.record.device_id.as_str()),
                )?;
            }
            fs::remove_file(&path)?;
            Ok(())
        })();
        if let Err(e) = result {
            failure = Some(e);
        }
    }
    failure.map_or(Ok(()), Err)
}

/// Start times of finalized sessions not yet delivered, so a restart can't rebuild
/// them from a still-active shared row. Includes entries retained only in memory.
pub(super) fn pending_starts() -> Result<HashSet<String>> {
    let mut starts: HashSet<_> = memory()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .values()
        .map(|pending| pending.record.started_at.clone())
        .collect();
    let entries = match fs::read_dir(Config::dir()?.join("outbox")) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(starts),
        Err(e) => return Err(e.into()),
    };
    for entry in entries {
        let path = entry?.path();
        if path.extension().is_none_or(|ext| ext != "json") {
            continue;
        }
        let text = match fs::read_to_string(&path) {
            Ok(text) => text,
            // The background retry may have just delivered this entry.
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e.into()),
        };
        // retry() keeps reporting an undecodable entry; it must not block recovery.
        match serde_json::from_str::<Pending>(&text) {
            Ok(pending) => {
                starts.insert(pending.record.started_at);
            }
            Err(e) => crate::log_line(&format!("unreadable outbox entry skipped: {e}")),
        }
    }
    Ok(starts)
}

#[cfg(test)]
mod tests;
