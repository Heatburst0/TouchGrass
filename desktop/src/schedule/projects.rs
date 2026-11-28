use std::collections::HashMap;
use std::time::{Duration, Instant};

type ProjectUploads = Vec<((String, String), Instant)>;

#[derive(Default)]
pub(super) struct ProjectDiscovery {
    last_scan: Option<Instant>,
    projects: Vec<(String, String)>,
    uploaded: HashMap<(String, String), Instant>,
    worker: Option<std::thread::JoinHandle<ProjectUploads>>,
}

impl ProjectDiscovery {
    pub(super) fn poll(&mut self, sb: &crate::supabase::Supabase, device_id: &str) {
        if self
            .last_scan
            .is_none_or(|at| at.elapsed() >= Duration::from_secs(6 * 60 * 60))
        {
            self.projects = crate::projects_scan::scan();
            self.last_scan = Some(Instant::now());
        }
        if self
            .worker
            .as_ref()
            .is_some_and(|worker| worker.is_finished())
        {
            if let Some(worker) = self.worker.take() {
                if let Ok(uploaded) = worker.join() {
                    self.uploaded.extend(uploaded);
                }
            }
        }
        if self.worker.is_some() {
            return;
        }
        let pending: Vec<_> = self
            .projects
            .iter()
            .filter(|pair| {
                self.uploaded
                    .get(*pair)
                    .is_none_or(|at| at.elapsed() >= Duration::from_secs(24 * 60 * 60))
            })
            .cloned()
            .collect();
        if pending.is_empty() {
            return;
        }
        let sb = sb.clone();
        let device_id = device_id.to_string();
        // Network requests must not delay foreground/input samples. Failures remain
        // eligible at the next poll; only successful writes refresh the cache.
        self.worker = Some(std::thread::spawn(move || {
            pending
                .into_iter()
                .filter_map(|(app, project)| {
                    sb.upsert_device_project(&device_id, &app, &project).ok()?;
                    Some(((app, project), Instant::now()))
                })
                .collect()
        }));
    }
}
