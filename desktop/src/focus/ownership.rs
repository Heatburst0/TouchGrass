/// PostgREST predicates must be applied atomically by PATCH, never read then upsert.
pub(crate) fn clear_filters(started: &str, origin: Option<&str>) -> Vec<(&'static str, String)> {
    let mut filters = vec![("started_at", format!("eq.{started}"))];
    if let Some(origin) = origin {
        filters.push(("origin_device_id", format!("eq.{origin}")));
    }
    filters
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn joined_clears_keep_start_ownership_and_owned_clears_also_keep_origin() {
        let started = "2026-11-28T10:00:00Z";
        assert_eq!(
            clear_filters(started, None),
            vec![("started_at", format!("eq.{started}"))]
        );
        assert_eq!(
            clear_filters(started, Some("laptop")),
            vec![
                ("started_at", format!("eq.{started}")),
                ("origin_device_id", "eq.laptop".into())
            ]
        );
        assert_ne!(
            clear_filters(started, None),
            clear_filters("2026-11-28T11:00:00Z", None)
        );
    }
}
