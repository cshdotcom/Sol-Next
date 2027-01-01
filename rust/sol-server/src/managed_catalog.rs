// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! Advertise only operator-enabled, priced routes. Never take a backend name
//! or a destination from the phone. The billing gateway owns all debits.
use super::{ALIAS, INTERNAL_MODEL, PublicModel};
use serde::{Deserialize, Serialize};
use std::{collections::HashSet, path::PathBuf};

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Offer {
    id: String,
    display_name: String,
    available: bool,
    recommended: bool,
    input_usd_per_million: String,
    output_usd_per_million: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    cached_usd_per_million: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    official_input_usd_per_million: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    official_output_usd_per_million: Option<String>,
}

#[derive(Default, Serialize)]
#[serde(transparent)]
pub(super) struct Catalog(Vec<Offer>);

pub(super) fn rate(value: &str) -> bool {
    let (whole, fraction) = value.split_once('.').unwrap_or((value, "0"));
    (1..=9).contains(&whole.len())
        && (whole == "0" || !whole.starts_with('0'))
        && (1..=12).contains(&fraction.len())
        && whole
            .bytes()
            .chain(fraction.bytes())
            .all(|b| b.is_ascii_digit())
}
impl Catalog {
    pub(super) fn load(path: PathBuf) -> Option<Self> {
        let meta = path.symlink_metadata().ok()?;
        if !path.is_absolute() || !meta.is_file() || meta.len() > 65536 {
            return None;
        }
        Self::parse(&std::fs::read(path).ok()?)
    }
    pub(super) fn parse(bytes: &[u8]) -> Option<Self> {
        let offers: Vec<Offer> = serde_json::from_slice(bytes).ok()?;
        let mut seen = HashSet::new();
        let mut recommended = 0;
        for item in &offers {
            let id = item.id.strip_prefix("go-")?;
            if !(1..=93).contains(&id.len())
                || item.id == INTERNAL_MODEL
                || !id.bytes().all(|c| {
                    c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'.' | b'-')
                })
                || !seen.insert(&item.id)
                || !(1..=64).contains(&item.display_name.len())
                || !item.display_name.as_bytes()[0].is_ascii_alphanumeric()
                || item.display_name.ends_with(' ')
                || !item
                    .display_name
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || b" ._()+-".contains(&c))
                || !rate(&item.input_usd_per_million)
                || !rate(&item.output_usd_per_million)
                || !item.cached_usd_per_million.as_deref().is_none_or(rate)
                || !item
                    .official_input_usd_per_million
                    .as_deref()
                    .is_none_or(rate)
                || !item
                    .official_output_usd_per_million
                    .as_deref()
                    .is_none_or(rate)
                || (item.official_input_usd_per_million.is_some()
                    != item.official_output_usd_per_million.is_some())
                || (item.recommended && !item.available)
                || (item.id == ALIAS && !item.available)
            {
                return None;
            }
            recommended += usize::from(item.recommended);
        }
        (seen.iter().any(|id| id.as_str() == ALIAS) && recommended <= 1 && offers.len() <= 128)
            .then_some(Self(offers))
    }
    pub(super) fn advertise(&self, status: &mut serde_json::Value) {
        if !self.0.is_empty() {
            status["models"] = serde_json::json!(self);
        }
    }
    pub(super) fn available(&self) -> impl Iterator<Item = PublicModel<'_>> {
        self.0.iter().filter(|m| m.available).map(|m| PublicModel {
            id: &m.id,
            display_name: &m.display_name,
            recommended: m.recommended,
            capability: "chat",
        })
    }
    pub(super) fn resolve(&self, name: &str) -> Option<(&str, &str)> {
        if name == ALIAS {
            return Some((ALIAS, INTERNAL_MODEL));
        }
        let offer = self
            .0
            .iter()
            .find(|item| item.id == name && item.available)?;
        Some((&offer.id, &offer.id))
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn row(id: &str) -> serde_json::Value {
        json!({"id":id,"display_name":"Example","available":true,"recommended":false,
            "input_usd_per_million":"0.1008","output_usd_per_million":"0.3024"})
    }
    #[test]
    fn only_enabled_models_are_routable() {
        let mut off = row("go-pending");
        off["available"] = false.into();
        let bytes = json!([row(ALIAS), row("go-a"), off]).to_string();
        let c = Catalog::parse(bytes.as_bytes()).unwrap();
        assert_eq!(c.resolve(ALIAS), Some((ALIAS, INTERNAL_MODEL)));
        assert_eq!(c.resolve("go-a"), Some(("go-a", "go-a")));
        for id in ["go-pending", INTERNAL_MODEL, "go-A", "other", ""] {
            assert!(c.resolve(id).is_none());
        }
        let mut view = json!({});
        c.advertise(&mut view);
        assert_eq!(view["models"][1]["input_usd_per_million"], "0.1008");
        assert!(Catalog::default().resolve("go-a").is_none());
    }
    #[test]
    fn reject_duplicate_routes_or_bad_quotes() {
        let mut bad = row("go-x");
        bad["input_usd_per_million"] = "-1".into();
        for other in [
            bad,
            row(ALIAS),
            row(INTERNAL_MODEL),
            row("go-../e"),
            row("go-"),
        ] {
            assert!(Catalog::parse(json!([row(ALIAS), other]).to_string().as_bytes()).is_none());
        }
        for v in ["01", "1e10", "0.", ".1", "NaN", "1.1.1", "-0"] {
            assert!(!rate(v));
        }
    }
}
