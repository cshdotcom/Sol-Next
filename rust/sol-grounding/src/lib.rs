//! `sol-grounding` — Compile-Time Typestate 5-Gate Zero-Misclick Grounding Engine,
//! NEON-friendly dHash TOCTOU Barrier, Occlusion-Safe Inner Point Geometry,
//! LCA Dual-Anchor Disambiguation, 200-Step Hierarchical MPC Lookahead Planner,
//! and Strict Word-Boundary Multi-Task DAG Splitter.

pub mod horizon_planner;
pub mod rsi_engine;

use regex::Regex;
use serde::{Deserialize, Serialize};
use sol_safety::{SafetyAuditResult, SafetyVerdict, evaluate_ui_action};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::OnceLock;
use thiserror::Error;

const MAX_OCCLUSION_CANDIDATES: usize = 16;
const MAX_ANCESTOR_WALK_LEVELS: usize = 4;
const MAX_DESCENDANT_DEPTH: usize = 64;
const MAX_SUBTREE_NODES: usize = 256;
const MAX_SUBTREE_DEPTH: usize = 16;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Rect {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

impl Rect {
    pub fn width(self) -> i32 {
        (self.right as i64)
            .saturating_sub(self.left as i64)
            .clamp(0, i32::MAX as i64) as i32
    }
    pub fn height(self) -> i32 {
        (self.bottom as i64)
            .saturating_sub(self.top as i64)
            .clamp(0, i32::MAX as i64) as i32
    }
    pub fn area(self) -> i64 {
        let w = (self.right as i64).saturating_sub(self.left as i64).max(0);
        let h = (self.bottom as i64).saturating_sub(self.top as i64).max(0);
        w.saturating_mul(h)
    }
    pub fn is_valid(self) -> bool {
        self.right > self.left && self.bottom > self.top
    }
    pub fn intersect(self, other: Rect) -> Option<Rect> {
        let r = Rect {
            left: self.left.max(other.left),
            top: self.top.max(other.top),
            right: self.right.min(other.right),
            bottom: self.bottom.min(other.bottom),
        };
        if r.is_valid() { Some(r) } else { None }
    }
    pub fn contains_rect(self, inner: Rect) -> bool {
        self.left <= inner.left
            && self.top <= inner.top
            && self.right >= inner.right
            && self.bottom >= inner.bottom
    }
    pub fn center(self) -> (i32, i32) {
        let cx = ((self.left as i64) + (self.right as i64)) / 2;
        let cy = ((self.top as i64) + (self.bottom as i64)) / 2;
        (cx as i32, cy as i32)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WindowTuple {
    pub display_id: i32,
    pub package_name: String,
    pub activity_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SceneNode {
    pub id: u32,
    pub parent_id: Option<u32>,
    pub text: String,
    pub content_desc: String,
    pub resource_id: String,
    pub bounds: Rect,
    pub z_order: i32,
    pub clickable: bool,
    pub editable: bool,
    pub is_password: bool,
    pub visible: bool,
}

impl SceneNode {
    /// Returns the safe display label of this node.
    /// Password nodes NEVER expose their `text` value (only non-identical accessibility `content_desc`).
    pub fn label(&self) -> &str {
        if self.is_password {
            let desc = self.content_desc.trim();
            if desc.is_empty() || desc == self.text.trim() {
                ""
            } else {
                desc
            }
        } else if !self.text.trim().is_empty() {
            self.text.trim()
        } else {
            self.content_desc.trim()
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SceneGraph {
    pub window: WindowTuple,
    pub screen_width: i32,
    pub screen_height: i32,
    pub status_bar_px: i32,
    pub nav_bar_px: i32,
    pub nodes: Vec<SceneNode>,
    pub screen_summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TargetSpec {
    pub element_id: Option<u32>,
    pub expected_label: String,
    pub container_anchor: Option<String>,
}

#[derive(Debug, Error)]
pub enum GroundingError {
    #[error("target not found: {0}")]
    NotFound(String),
    #[error("ambiguous target ({0} candidates) — anchor or crop-zoom required")]
    Ambiguous(usize),
    #[error("target occluded or offscreen")]
    OccludedOrOffscreen,
    #[error("display isolation violation: expected display {expected}, got {actual}")]
    DisplayMismatch { expected: i32, actual: i32 },
    #[error("window changed before click (TOCTOU): {0}")]
    WindowDrifted(String),
    #[error("visual ROI changed before click (TOCTOU dHash hamming={0} > {1})")]
    VisualDrifted(u32, u32),
    #[error("blocked by safety kernel: {0:?}")]
    SafetyBlocked(SafetyAuditResult),
}

// ---------------------------------------------------------------------------
// Compile-Time Sealed Typestate Chain:
// RawIntent -> AnchoredTarget -> FreshnessProven -> SafetyCleared
// All fields are private so NO external crate can forge or mutate verified tokens!
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct RawIntent {
    pub target: TargetSpec,
    pub required_display_id: i32,
}

#[derive(Debug, Clone)]
pub struct AnchoredTarget {
    node_id: u32,
    label: String,
    container_context: String,
    safe_rect: Rect,
    point: (i32, i32),
    roi_dhash: u64,
    window: WindowTuple,
    screen_summary: String,
    _sealed: (),
}

impl AnchoredTarget {
    pub fn node_id(&self) -> u32 {
        self.node_id
    }
    pub fn label(&self) -> &str {
        &self.label
    }
    pub fn container_context(&self) -> &str {
        &self.container_context
    }
    pub fn safe_rect(&self) -> Rect {
        self.safe_rect
    }
    pub fn point(&self) -> (i32, i32) {
        self.point
    }
    pub fn roi_dhash(&self) -> u64 {
        self.roi_dhash
    }
    pub fn window(&self) -> &WindowTuple {
        &self.window
    }
    pub fn screen_summary(&self) -> &str {
        &self.screen_summary
    }
}

#[derive(Debug, Clone)]
pub struct FreshnessProven {
    anchored: AnchoredTarget,
    adjusted_point: (i32, i32),
    drift_px: (i32, i32),
    hamming_dist: u32,
    _sealed: (),
}

impl FreshnessProven {
    pub fn anchored(&self) -> &AnchoredTarget {
        &self.anchored
    }
    pub fn adjusted_point(&self) -> (i32, i32) {
        self.adjusted_point
    }
    pub fn drift_px(&self) -> (i32, i32) {
        self.drift_px
    }
    pub fn hamming_dist(&self) -> u32 {
        self.hamming_dist
    }
}

#[derive(Debug, Clone)]
pub struct SafetyCleared {
    proven: FreshnessProven,
    audit: SafetyAuditResult,
    _sealed: (),
}

impl SafetyCleared {
    pub fn proven(&self) -> &FreshnessProven {
        &self.proven
    }
    pub fn anchored(&self) -> &AnchoredTarget {
        self.proven.anchored()
    }
    pub fn audit(&self) -> &SafetyAuditResult {
        &self.audit
    }
    pub fn node_id(&self) -> u32 {
        self.proven.anchored.node_id
    }
    pub fn label(&self) -> &str {
        &self.proven.anchored.label
    }
    pub fn point(&self) -> (i32, i32) {
        self.proven.adjusted_point
    }
    pub fn adjusted_point(&self) -> (i32, i32) {
        self.proven.adjusted_point
    }
    pub fn safe_rect(&self) -> Rect {
        self.proven.anchored.safe_rect
    }
    pub fn roi_dhash(&self) -> u64 {
        self.proven.anchored.roi_dhash
    }
    pub fn window(&self) -> &WindowTuple {
        &self.proven.anchored.window
    }
    pub fn hamming_dist(&self) -> u32 {
        self.proven.hamming_dist
    }
}

/// Only types implementing `DisplayActuator` can inject touches, and they ONLY accept `SafetyCleared`.
pub trait DisplayActuator {
    type Error;
    fn inject_tap(&mut self, cleared: SafetyCleared) -> Result<(), Self::Error>;
}

// ---------------------------------------------------------------------------
// Gate 1–3: Exact Disambiguation (ZERO substring expansion!) + Occlusion-Safe Inner Point
// ---------------------------------------------------------------------------

/// Prunes rectangles that are strictly smaller than 16x16 or completely contained inside another
/// candidate rectangle, then retains the top `MAX_OCCLUSION_CANDIDATES` by area.
fn prune_occlusion_candidates(mut rects: Vec<Rect>) -> Vec<Rect> {
    rects.retain(|r| r.is_valid() && r.width() >= 16 && r.height() >= 16);
    rects.sort_by_key(|b| std::cmp::Reverse(b.area()));
    let mut kept: Vec<Rect> = Vec::with_capacity(rects.len().min(MAX_OCCLUSION_CANDIDATES));
    for r in rects {
        if kept.iter().any(|existing| existing.contains_rect(r)) {
            continue;
        }
        kept.push(r);
        if kept.len() >= MAX_OCCLUSION_CANDIDATES {
            break;
        }
    }
    kept
}

/// Computes the occlusion-safe clickable sub-rectangle by subtracting all higher-z-order
/// visible occluders (dialogs, floating overlays, nav/status bars) across a bounded candidate
/// list (up to 16 maximal remaining rectangles, avoiding greedy order-dependent failures),
/// choosing the largest valid remaining rectangle, and shrinking edges by 15%.
pub fn compute_occlusion_safe_rect(
    target: Rect,
    target_z: i32,
    occluders: &[(Rect, i32)],
    screen_w: i32,
    screen_h: i32,
    status_bar_px: i32,
    nav_bar_px: i32,
) -> Option<Rect> {
    if !target.is_valid() || screen_w <= 0 || screen_h <= 0 {
        return None;
    }
    let vp_left = 8.min(screen_w);
    let vp_top = status_bar_px.max(0);
    let vp_right = screen_w.saturating_sub(8).max(vp_left);
    let vp_bottom = screen_h.saturating_sub(nav_bar_px.max(0)).max(vp_top);
    let safe_viewport = Rect {
        left: vp_left,
        top: vp_top,
        right: vp_right,
        bottom: vp_bottom,
    };
    let initial = target.intersect(safe_viewport)?;
    if initial.width() < 16 || initial.height() < 16 {
        return None;
    }

    let mut candidates = vec![initial];

    for &(occ, oz) in occluders {
        if oz <= target_z || !occ.is_valid() {
            continue;
        }
        let mut next = Vec::with_capacity(candidates.len() * 2);
        for rect in candidates {
            let Some(ov) = rect.intersect(occ) else {
                next.push(rect);
                continue;
            };
            // Emit the 4 maximal remaining strips around the overlapping occluder region.
            let strips = [
                Rect { left: rect.left, top: rect.top, right: ov.left, bottom: rect.bottom },
                Rect { left: ov.right, top: rect.top, right: rect.right, bottom: rect.bottom },
                Rect { left: rect.left, top: rect.top, right: rect.right, bottom: ov.top },
                Rect { left: rect.left, top: ov.bottom, right: rect.right, bottom: rect.bottom },
            ];
            for s in strips {
                if s.is_valid() && s.width() >= 16 && s.height() >= 16 {
                    next.push(s);
                }
            }
        }
        candidates = prune_occlusion_candidates(next);
        if candidates.is_empty() {
            return None;
        }
    }

    let best = candidates.into_iter().max_by_key(|r| r.area())?;
    if best.width() < 16 || best.height() < 16 {
        return None;
    }

    // Shrink by 15% inward for anti-misclick edge safety.
    let dx = ((best.width() as f32) * 0.15) as i32;
    let dy = ((best.height() as f32) * 0.15) as i32;
    let shrunk_left = best.left.saturating_add(dx);
    let shrunk_top = best.top.saturating_add(dy);
    let shrunk = Rect {
        left: shrunk_left,
        top: shrunk_top,
        right: best.right.saturating_sub(dx).max(shrunk_left.saturating_add(1)),
        bottom: best.bottom.saturating_sub(dy).max(shrunk_top.saturating_add(1)),
    };
    Some(shrunk)
}

fn build_children_index(graph: &SceneGraph) -> (HashMap<u32, &SceneNode>, HashMap<u32, Vec<u32>>) {
    let mut by_id: HashMap<u32, &SceneNode> = HashMap::with_capacity(graph.nodes.len());
    let mut children: HashMap<u32, Vec<u32>> = HashMap::new();
    for n in &graph.nodes {
        by_id.entry(n.id).or_insert(n);
        if let Some(pid) = n.parent_id {
            children.entry(pid).or_default().push(n.id);
        }
    }
    (by_id, children)
}

/// Recursively collects visible, non-password text across the bounded subtree rooted at `ancestor_id`
/// with full cycle protection (`visited` set + depth and node caps).
/// When `exclude_subtree_root` is `Some(id)`, that node AND its entire descendant subtree are skipped.
fn collect_subtree_text_indexed(
    by_id: &HashMap<u32, &SceneNode>,
    children: &HashMap<u32, Vec<u32>>,
    ancestor_id: u32,
    exclude_subtree_root: Option<u32>,
) -> String {
    let mut visited: HashSet<u32> = HashSet::new();
    let mut queue: VecDeque<(u32, usize)> = VecDeque::new();
    let mut out: Vec<&str> = Vec::new();

    if exclude_subtree_root == Some(ancestor_id) {
        return String::new();
    }
    visited.insert(ancestor_id);
    queue.push_back((ancestor_id, 0));

    while let Some((nid, depth)) = queue.pop_front() {
        if visited.len() > MAX_SUBTREE_NODES {
            break;
        }
        if exclude_subtree_root == Some(nid) {
            continue;
        }
        if let Some(node) = by_id.get(&nid) {
            if !node.visible {
                continue;
            }
            if !node.is_password {
                let lbl = node.label();
                if !lbl.is_empty() {
                    out.push(lbl);
                }
            }
        }
        if depth < MAX_SUBTREE_DEPTH
            && let Some(kids) = children.get(&nid)
        {
            for &kid in kids {
                if exclude_subtree_root == Some(kid) {
                    continue;
                }
                if visited.len() >= MAX_SUBTREE_NODES {
                    break;
                }
                if visited.insert(kid) {
                    queue.push_back((kid, depth + 1));
                }
            }
        }
    }
    out.join(" ")
}

fn collect_ancestors(
    by_id: &HashMap<u32, &SceneNode>,
    node: &SceneNode,
    max_levels: usize,
) -> Vec<u32> {
    let mut out = Vec::with_capacity(max_levels);
    let mut seen: HashSet<u32> = HashSet::new();
    seen.insert(node.id);
    let mut cur = node.parent_id;
    while let Some(pid) = cur {
        if out.len() >= max_levels || !seen.insert(pid) {
            break;
        }
        out.push(pid);
        cur = by_id.get(&pid).and_then(|n| n.parent_id);
    }
    out
}

fn is_self_or_descendant(
    parent_map: &HashMap<u32, Option<u32>>,
    node_id: u32,
    ancestor_id: u32,
) -> bool {
    if node_id == ancestor_id {
        return true;
    }
    let mut cur = node_id;
    let mut seen: HashSet<u32> = HashSet::new();
    seen.insert(cur);
    for _ in 0..MAX_DESCENDANT_DEPTH {
        match parent_map.get(&cur).copied().flatten() {
            Some(pid) if pid == ancestor_id => return true,
            Some(pid) if seen.insert(pid) => cur = pid,
            _ => return false,
        }
    }
    false
}

/// Gate 1–3: Resolves `RawIntent` into a sealed `AnchoredTarget` using exact ID or exact label +
/// multi-level LCA parent-card disambiguation (NEVER substring-expanding short verbs like "取消关注" -> "取消"!).
pub fn anchor_target(
    intent: RawIntent,
    graph: &SceneGraph,
    roi_dhash: u64,
) -> Result<AnchoredTarget, GroundingError> {
    if graph.window.display_id != intent.required_display_id {
        return Err(GroundingError::DisplayMismatch {
            expected: intent.required_display_id,
            actual: graph.window.display_id,
        });
    }

    let (by_id, children) = build_children_index(graph);
    let expected_l = intent.target.expected_label.trim().to_lowercase();
    let anchor_l = intent
        .target
        .container_anchor
        .as_deref()
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());

    // 1. Direct element #ID resolution (with strict exact case-insensitive label check if expected_label given)
    let matched: &SceneNode = if let Some(eid) = intent.target.element_id {
        let node = graph
            .nodes
            .iter()
            .find(|n| n.id == eid && n.visible)
            .ok_or_else(|| GroundingError::NotFound(format!("#{eid}")))?;
        if !expected_l.is_empty() {
            let nl = node.label().to_lowercase();
            // P1-7: Require exact case-insensitive label match (reject empty label & substring match!)
            if nl.is_empty() || nl != expected_l {
                return Err(GroundingError::NotFound(format!(
                    "#{eid} label '{}' != expected '{}'",
                    node.label(),
                    intent.target.expected_label
                )));
            }
        }
        node
    } else {
        if expected_l.is_empty() {
            return Err(GroundingError::NotFound("empty expected_label".into()));
        }
        // 2. Exact case-insensitive label match (ZERO reverse substring expansion!)
        let mut candidates: Vec<&SceneNode> = graph
            .nodes
            .iter()
            .filter(|n| n.visible && n.label().to_lowercase() == expected_l)
            .collect();

        if candidates.is_empty() {
            return Err(GroundingError::NotFound(intent.target.expected_label.clone()));
        }

        // 3. Multi-level (up to 4 ancestor levels) LCA Parent-Card Anchor Disambiguation
        if candidates.len() > 1
            && let Some(ref anc) = anchor_l
        {
            let mut narrowed: Vec<&SceneNode> = Vec::new();
            for level in 0..MAX_ANCESTOR_WALK_LEVELS {
                let hits: Vec<&SceneNode> = candidates
                    .iter()
                    .copied()
                    .filter(|n| {
                        let ancs = collect_ancestors(&by_id, n, MAX_ANCESTOR_WALK_LEVELS);
                        ancs.get(level).is_some_and(|&aid| {
                            collect_subtree_text_indexed(&by_id, &children, aid, None)
                                .to_lowercase()
                                .contains(anc)
                        })
                    })
                    .collect();
                if hits.len() == 1 {
                    narrowed = hits;
                    break;
                }
                if hits.len() > 1 {
                    narrowed = hits;
                    break;
                }
            }
            candidates = narrowed;
        }

        // P1-7: Prefer clickable || editable controls over static headers with identical labels
        if candidates.len() > 1 {
            let interactive: Vec<&SceneNode> = candidates
                .iter()
                .copied()
                .filter(|n| n.clickable || n.editable)
                .collect();
            if !interactive.is_empty() {
                candidates = interactive;
            }
        }

        if candidates.is_empty() {
            return Err(GroundingError::NotFound(format!(
                "{} with anchor {:?}",
                intent.target.expected_label, intent.target.container_anchor
            )));
        }
        if candidates.len() > 1 {
            return Err(GroundingError::Ambiguous(candidates.len()));
        }
        candidates[0]
    };

    // P0-8: Occlusion subtraction against higher-z-order visible nodes, excluding matched AND ALL its descendants!
    let parent_map: HashMap<u32, Option<u32>> =
        graph.nodes.iter().map(|n| (n.id, n.parent_id)).collect();
    let occluders: Vec<(Rect, i32)> = graph
        .nodes
        .iter()
        .filter(|n| {
            n.visible
                && n.z_order > matched.z_order
                && !is_self_or_descendant(&parent_map, n.id, matched.id)
        })
        .map(|n| (n.bounds, n.z_order))
        .collect();

    let safe_rect = compute_occlusion_safe_rect(
        matched.bounds,
        matched.z_order,
        &occluders,
        graph.screen_width,
        graph.screen_height,
        graph.status_bar_px,
        graph.nav_bar_px,
    )
    .ok_or(GroundingError::OccludedOrOffscreen)?;

    // P1-4: Walk up to 4 ancestor levels for rich nested Card -> Row -> Button / Column -> Text
    // container_context, picking the closest ancestor carrying sibling context (excluding passwords!).
    let ancestors = collect_ancestors(&by_id, matched, MAX_ANCESTOR_WALK_LEVELS);
    let mut container_context = String::new();
    for &aid in &ancestors {
        let sibling_ctx = collect_subtree_text_indexed(&by_id, &children, aid, Some(matched.id));
        if !sibling_ctx.is_empty() {
            container_context = collect_subtree_text_indexed(&by_id, &children, aid, None);
            break;
        }
    }
    if container_context.is_empty()
        && let Some(&first_parent) = ancestors.first()
    {
        container_context = collect_subtree_text_indexed(&by_id, &children, first_parent, None);
    }

    Ok(AnchoredTarget {
        node_id: matched.id,
        label: matched.label().to_string(),
        container_context,
        point: safe_rect.center(),
        safe_rect,
        roi_dhash,
        window: graph.window.clone(),
        screen_summary: graph.screen_summary.clone(),
        _sealed: (),
    })
}

// ---------------------------------------------------------------------------
// Gate 4a: Sub-3ms 64-bit dHash TOCTOU Freshness Barrier
// ---------------------------------------------------------------------------

/// Computes a fast 64-bit horizontal gradient difference hash (9x8 grayscale downsample -> 64 bits)
/// over an RGBA8888 ROI rectangle. Executes in < 0.2ms on ARM64 NEON / scalar.
/// Returns `None` if `roi` is invalid, does not intersect `(0..img_w, 0..img_h)`, or buffer sizes overflow.
pub fn compute_roi_dhash_rgba(
    rgba: &[u8],
    stride_bytes: usize,
    img_w: usize,
    img_h: usize,
    roi: Rect,
) -> Option<u64> {
    if img_w == 0 || img_h == 0 || !roi.is_valid() {
        return None;
    }
    let row_bytes = img_w.checked_mul(4)?;
    if stride_bytes < row_bytes {
        return None;
    }
    let required_bytes = stride_bytes.checked_mul(img_h)?;
    if rgba.len() < required_bytes {
        return None;
    }

    let img_w_i64 = i64::try_from(img_w).ok()?;
    let img_h_i64 = i64::try_from(img_h).ok()?;
    let ix0 = (roi.left as i64).max(0);
    let iy0 = (roi.top as i64).max(0);
    let ix1 = (roi.right as i64).min(img_w_i64);
    let iy1 = (roi.bottom as i64).min(img_h_i64);
    if ix1 <= ix0 || iy1 <= iy0 {
        return None;
    }

    let x0 = usize::try_from(ix0).ok()?;
    let y0 = usize::try_from(iy0).ok()?;
    let x1 = usize::try_from(ix1).ok()?;
    let y1 = usize::try_from(iy1).ok()?;
    let rw = x1 - x0;
    let rh = y1 - y0;

    let mut luma = [0u16; 9 * 8];
    for gy in 0..8usize {
        let py_off = gy.checked_mul(rh)?.checked_add(rh / 2)? / 8;
        let py = y0.checked_add(py_off)?.min(img_h - 1);
        let row_off = py.checked_mul(stride_bytes)?;
        for gx in 0..9usize {
            let px_off = gx.checked_mul(rw)?.checked_add(rw / 2)? / 9;
            let px = x0.checked_add(px_off)?.min(img_w - 1);
            let off = row_off.checked_add(px.checked_mul(4)?)?;
            let r = *rgba.get(off)? as u16;
            let g = *rgba.get(off.checked_add(1)?)? as u16;
            let b = *rgba.get(off.checked_add(2)?)? as u16;
            luma[gy * 9 + gx] = (r * 77 + g * 150 + b * 29) >> 8;
        }
    }

    let mut hash = 0u64;
    let mut bit = 0u32;
    for gy in 0..8 {
        for gx in 0..8 {
            if luma[gy * 9 + gx] > luma[gy * 9 + gx + 1] {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }
    Some(hash)
}

/// Gate 4a: Verifies window identity + visual freshness right before injecting touch.
pub fn prove_freshness(
    anchored: AnchoredTarget,
    live_window: &WindowTuple,
    live_roi_dhash: u64,
    max_hamming: u32,
) -> Result<FreshnessProven, GroundingError> {
    if live_window.display_id != anchored.window.display_id {
        return Err(GroundingError::DisplayMismatch {
            expected: anchored.window.display_id,
            actual: live_window.display_id,
        });
    }
    if live_window.package_name != anchored.window.package_name
        || live_window.activity_name != anchored.window.activity_name
    {
        return Err(GroundingError::WindowDrifted(format!(
            "{}/{} -> {}/{}",
            anchored.window.package_name,
            anchored.window.activity_name,
            live_window.package_name,
            live_window.activity_name
        )));
    }
    let dist = (anchored.roi_dhash ^ live_roi_dhash).count_ones();
    if dist > max_hamming {
        return Err(GroundingError::VisualDrifted(dist, max_hamming));
    }
    Ok(FreshnessProven {
        adjusted_point: anchored.point,
        drift_px: (0, 0),
        hamming_dist: dist,
        anchored,
        _sealed: (),
    })
}

/// Gate 4b: Runs `sol-safety` Deny-First Payment/CAPTCHA check to mint a sealed `SafetyCleared` token.
pub fn clear_safety(proven: FreshnessProven) -> Result<SafetyCleared, GroundingError> {
    let audit = evaluate_ui_action(
        &proven.anchored.label,
        &proven.anchored.container_context,
        &proven.anchored.screen_summary,
    );
    match audit.verdict {
        SafetyVerdict::Allow => Ok(SafetyCleared {
            proven,
            audit,
            _sealed: (),
        }),
        _ => Err(GroundingError::SafetyBlocked(audit)),
    }
}

// ---------------------------------------------------------------------------
// Strict Word-Boundary Multi-Task DAG Splitter (Fixes "flight"->IG / "online"->LINE!)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SplitSubTask {
    pub app_key: String,
    pub instruction: String,
}

static APP_PATTERNS: OnceLock<Vec<(&'static str, Regex)>> = OnceLock::new();

fn app_patterns() -> &'static [(&'static str, Regex)] {
    APP_PATTERNS.get_or_init(|| {
        let specs: &[(&str, &str)] = &[
            ("wechat", r"(?i)(微信|\bwechat\b)"),
            ("taobao", r"(?i)(淘宝|\btaobao\b)"),
            ("jd", r"(?i)(京东|\bjd\.com\b)"),
            ("pdd", r"(?i)(拼多多|\bpinduoduo\b|\bpdd\b)"),
            ("xianyu", r"(?i)(闲鱼|\bxianyu\b)"),
            ("meituan", r"(?i)(美团|\bmeituan\b)"),
            ("douyin", r"(?i)(抖音|\bdouyin\b|\btiktok\b)"),
            ("xiaohongshu", r"(?i)(小红书|\brednote\b|\bxhs\b)"),
            ("bilibili", r"(?i)(哔哩哔哩|b站|\bbilibili\b)"),
            ("chrome", r"(?i)(\bchrome\b|谷歌浏览器)"),
            ("instagram", r"(?i)(\binstagram\b|\big\b)"),
            ("line", r"(?i)(\bline\s+app\b|用\s*line|打开\s*line)"),
            ("whatsapp", r"(?i)(\bwhatsapp\b)"),
            ("telegram", r"(?i)(\btelegram\b|\btg\b)"),
            ("gmail", r"(?i)(\bgmail\b)"),
            ("notion", r"(?i)(\bnotion\b)"),
            ("github", r"(?i)(\bgithub\b)"),
            ("amazon", r"(?i)(\bamazon\b|亚马逊)"),
            ("youtube", r"(?i)(\byoutube\b)"),
            ("maps", r"(?i)(高德地图|百度地图|\bgoogle\s+maps\b)"),
        ];
        specs
            .iter()
            .map(|(k, pat)| (*k, Regex::new(pat).expect("valid app regex")))
            .collect()
    })
}

/// Detects distinct apps referenced in a user instruction using strict ASCII word boundaries.
pub fn detect_distinct_apps(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for (key, re) in app_patterns() {
        if re.is_match(text) {
            out.push((*key).to_string());
        }
    }
    out
}

/// Splits a clause containing >= 2 apps at occurrences of `sep` where left and right sides
/// reference distinct app sets (avoiding splitting inside numbers like `1,500` or inside a
/// single app's object list).
fn split_multi_app_clause<'a>(clause: &'a str, sep: &Regex) -> Vec<&'a str> {
    if detect_distinct_apps(clause).len() < 2 {
        return vec![clause];
    }
    let bytes = clause.as_bytes();
    let mut out = Vec::new();
    let mut seg_start = 0usize;
    for m in sep.find_iter(clause) {
        // Never split a comma flanked by ASCII digits (e.g. "1,500")
        if m.as_str() == ","
            && m.start() > 0
            && m.end() < bytes.len()
            && bytes[m.start() - 1].is_ascii_digit()
            && bytes[m.end()].is_ascii_digit()
        {
            continue;
        }
        let left = clause[seg_start..m.start()].trim();
        let right = clause[m.end()..].trim();
        if left.is_empty() || right.is_empty() {
            continue;
        }
        let left_apps = detect_distinct_apps(left);
        let right_apps = detect_distinct_apps(right);
        if !left_apps.is_empty() && !right_apps.is_empty() && left_apps != right_apps {
            out.push(left);
            seg_start = m.end();
        }
    }
    let tail = clause[seg_start..].trim();
    if !tail.is_empty() {
        out.push(tail);
    }
    out
}

/// Splits a multi-app parallel request ONLY when >= 2 genuinely distinct apps are detected
/// (never splits decimals like `1.5`, single-app idioms like `一边看视频一边点赞`, or words like `flight`/`online`).
pub fn split_parallel_tasks(prompt: &str) -> Vec<SplitSubTask> {
    let apps = detect_distinct_apps(prompt);
    if apps.len() < 2 {
        return Vec::new();
    }
    // Tier 1: Strong clause separators
    static STRONG_SEP: OnceLock<Regex> = OnceLock::new();
    let strong_sep = STRONG_SEP.get_or_init(|| {
        Regex::new(r"(?i)(?:同时|并且|顺便|以及|；|;|\band\s+also\b|\band\s+then\b|\bwhile\b|\n)")
            .expect("valid strong sep")
    });
    // Tier 2: Punctuation separators when a clause still spans >= 2 apps
    static PUNCT_SEP: OnceLock<Regex> = OnceLock::new();
    let punct_sep = PUNCT_SEP.get_or_init(|| Regex::new(r"(?:、|，|,)").expect("valid punct sep"));
    // Tier 3: Conjunction separators ("和", "与", "跟", "\band\b") when a clause still spans >= 2 apps
    static CONJ_SEP: OnceLock<Regex> = OnceLock::new();
    let conj_sep =
        CONJ_SEP.get_or_init(|| Regex::new(r"(?i)(?:和|与|跟|\band\b)").expect("valid conj sep"));

    let tier1: Vec<&str> = strong_sep
        .split(prompt)
        .map(str::trim)
        .filter(|c| !c.is_empty())
        .collect();
    let tier2: Vec<&str> = tier1
        .into_iter()
        .flat_map(|c| split_multi_app_clause(c, punct_sep))
        .collect();
    let clauses: Vec<&str> = tier2
        .into_iter()
        .flat_map(|c| split_multi_app_clause(c, conj_sep))
        .collect();

    let mut tasks = Vec::new();
    for app in &apps {
        let matched_clause = clauses
            .iter()
            .find(|c| detect_distinct_apps(c).iter().any(|a| a == app))
            .copied()
            .unwrap_or(prompt.trim());
        tasks.push(SplitSubTask {
            app_key: app.clone(),
            instruction: matched_clause.to_string(),
        });
    }
    tasks.truncate(4);
    tasks
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_graph() -> SceneGraph {
        SceneGraph {
            window: WindowTuple {
                display_id: 1,
                package_name: "com.example.shop".into(),
                activity_name: ".DetailActivity".into(),
            },
            screen_width: 1080,
            screen_height: 2400,
            status_bar_px: 96,
            nav_bar_px: 120,
            screen_summary: "商品列表".into(),
            nodes: vec![
                SceneNode {
                    id: 1,
                    parent_id: None,
                    text: "取消关注".into(),
                    content_desc: "".into(),
                    resource_id: "btn_unfollow".into(),
                    bounds: Rect { left: 100, top: 300, right: 340, bottom: 400 },
                    z_order: 1,
                    clickable: true,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 10,
                    parent_id: None,
                    text: "G105 08:30".into(),
                    content_desc: "".into(),
                    resource_id: "card_1".into(),
                    bounds: Rect { left: 40, top: 500, right: 1040, bottom: 700 },
                    z_order: 1,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 11,
                    parent_id: Some(10),
                    text: "预订".into(),
                    content_desc: "".into(),
                    resource_id: "btn_book".into(),
                    bounds: Rect { left: 780, top: 550, right: 1000, bottom: 650 },
                    z_order: 2,
                    clickable: true,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 20,
                    parent_id: None,
                    text: "G107 09:30".into(),
                    content_desc: "".into(),
                    resource_id: "card_2".into(),
                    bounds: Rect { left: 40, top: 740, right: 1040, bottom: 940 },
                    z_order: 1,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 21,
                    parent_id: Some(20),
                    text: "预订".into(),
                    content_desc: "".into(),
                    resource_id: "btn_book".into(),
                    bounds: Rect { left: 780, top: 790, right: 1000, bottom: 890 },
                    z_order: 2,
                    clickable: true,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
            ],
        }
    }

    #[test]
    fn exact_disambiguation_never_confuses_unfollow_with_cancel_and_uses_lca_anchor() {
        let g = sample_graph();
        // Searching for "取消" MUST NOT match "取消关注"!
        let res = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: None,
                    expected_label: "取消".into(),
                    container_anchor: None,
                },
                required_display_id: 1,
            },
            &g,
            0xABCD,
        );
        assert!(matches!(res, Err(GroundingError::NotFound(_))));

        // Ambiguous "预订" without anchor MUST fail Ambiguous(2) instead of guessing!
        let amb = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: None,
                    expected_label: "预订".into(),
                    container_anchor: None,
                },
                required_display_id: 1,
            },
            &g,
            0xABCD,
        );
        assert!(matches!(amb, Err(GroundingError::Ambiguous(2))));

        // With LCA parent-card anchor "G107", resolves uniquely to #21!
        let anchored = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: None,
                    expected_label: "预订".into(),
                    container_anchor: Some("G107".into()),
                },
                required_display_id: 1,
            },
            &g,
            0xABCD,
        )
        .unwrap();
        assert_eq!(anchored.node_id(), 21);

        // Display mismatch blocks leaking onto Display 0!
        let leak = prove_freshness(
            anchored.clone(),
            &WindowTuple {
                display_id: 0,
                package_name: "com.example.shop".into(),
                activity_name: ".DetailActivity".into(),
            },
            0xABCD,
            6,
        );
        assert!(matches!(
            leak,
            Err(GroundingError::DisplayMismatch { expected: 1, actual: 0 })
        ));

        // TOCTOU visual drift aborts click before actuation!
        let drifted = prove_freshness(anchored.clone(), &g.window, 0xFFFF_FFFF_FFFF_FFFF, 6);
        assert!(matches!(drifted, Err(GroundingError::VisualDrifted(_, 6))));

        // Clean freshness + non-payment safety clearance succeeds!
        let proven = prove_freshness(anchored, &g.window, 0xABCD, 6).unwrap();
        let cleared = clear_safety(proven).unwrap();
        assert_eq!(cleared.node_id(), 21);
        assert_eq!(cleared.proven().anchored().node_id(), 21);
    }

    #[test]
    fn self_descendants_never_occlude_parent_and_nested_lca_excludes_passwords() {
        let g = SceneGraph {
            window: WindowTuple {
                display_id: 1,
                package_name: "com.example.bank".into(),
                activity_name: ".CardActivity".into(),
            },
            screen_width: 1080,
            screen_height: 2400,
            status_bar_px: 96,
            nav_bar_px: 120,
            screen_summary: "卡片列表".into(),
            nodes: vec![
                // Card 1: Card -> Column -> Text("Flight A") + Password("secret123") + Row -> Button("选择") -> ChildText("选择")
                SceneNode {
                    id: 100,
                    parent_id: None,
                    text: "".into(),
                    content_desc: "".into(),
                    resource_id: "card_a".into(),
                    bounds: Rect { left: 40, top: 200, right: 1040, bottom: 500 },
                    z_order: 1,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 101,
                    parent_id: Some(100),
                    text: "".into(),
                    content_desc: "".into(),
                    resource_id: "col_a".into(),
                    bounds: Rect { left: 60, top: 220, right: 600, bottom: 480 },
                    z_order: 2,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 102,
                    parent_id: Some(101),
                    text: "Flight A".into(),
                    content_desc: "".into(),
                    resource_id: "txt_a".into(),
                    bounds: Rect { left: 80, top: 240, right: 400, bottom: 320 },
                    z_order: 3,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 103,
                    parent_id: Some(101),
                    text: "SuperSecretPass123".into(),
                    content_desc: "".into(),
                    resource_id: "pwd_a".into(),
                    bounds: Rect { left: 80, top: 330, right: 400, bottom: 400 },
                    z_order: 3,
                    clickable: false,
                    editable: true,
                    is_password: true,
                    visible: true,
                },
                SceneNode {
                    id: 104,
                    parent_id: Some(100),
                    text: "".into(),
                    content_desc: "".into(),
                    resource_id: "row_a".into(),
                    bounds: Rect { left: 700, top: 250, right: 1000, bottom: 420 },
                    z_order: 2,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 105,
                    parent_id: Some(104),
                    text: "选择".into(),
                    content_desc: "".into(),
                    resource_id: "btn_select_a".into(),
                    bounds: Rect { left: 720, top: 270, right: 980, bottom: 400 },
                    z_order: 3,
                    clickable: true,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                // Higher-z child TextView completely covering parent button #105 (must NOT self-occlude!)
                SceneNode {
                    id: 106,
                    parent_id: Some(105),
                    text: "inner_icon".into(),
                    content_desc: "".into(),
                    resource_id: "icon_a".into(),
                    bounds: Rect { left: 720, top: 270, right: 980, bottom: 400 },
                    z_order: 4,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                // Card 2 with duplicate "选择"
                SceneNode {
                    id: 200,
                    parent_id: None,
                    text: "Flight B".into(),
                    content_desc: "".into(),
                    resource_id: "card_b".into(),
                    bounds: Rect { left: 40, top: 540, right: 1040, bottom: 840 },
                    z_order: 1,
                    clickable: false,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
                SceneNode {
                    id: 205,
                    parent_id: Some(200),
                    text: "选择".into(),
                    content_desc: "".into(),
                    resource_id: "btn_select_b".into(),
                    bounds: Rect { left: 720, top: 600, right: 980, bottom: 730 },
                    z_order: 3,
                    clickable: true,
                    editable: false,
                    is_password: false,
                    visible: true,
                },
            ],
        };

        // Password node label must NEVER leak password text
        assert_eq!(g.nodes[3].label(), "");

        // 2-level nested Card -> Row -> Button disambiguates via "Flight A" inside Card -> Column -> Text
        // and child #106 does NOT self-occlude button #105!
        let anchored = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: None,
                    expected_label: "选择".into(),
                    container_anchor: Some("Flight A".into()),
                },
                required_display_id: 1,
            },
            &g,
            0x1111,
        )
        .expect("nested LCA + non-self-occluding button must resolve");
        assert_eq!(anchored.node_id(), 105);
        assert!(anchored.container_context().contains("Flight A"));
        // Password text MUST NOT leak into container_context!
        assert!(!anchored.container_context().contains("SuperSecretPass123"));
    }

    #[test]
    fn element_id_enforces_exact_label_and_prefers_clickable_over_static_header() {
        let mut g = sample_graph();
        // Add a non-clickable header "设置" + clickable button "设置"
        g.nodes.push(SceneNode {
            id: 30,
            parent_id: None,
            text: "设置".into(),
            content_desc: "".into(),
            resource_id: "header_settings".into(),
            bounds: Rect { left: 40, top: 120, right: 300, bottom: 200 },
            z_order: 1,
            clickable: false,
            editable: false,
            is_password: false,
            visible: true,
        });
        g.nodes.push(SceneNode {
            id: 31,
            parent_id: None,
            text: "设置".into(),
            content_desc: "".into(),
            resource_id: "btn_settings".into(),
            bounds: Rect { left: 700, top: 120, right: 980, bottom: 200 },
            z_order: 1,
            clickable: true,
            editable: false,
            is_password: false,
            visible: true,
        });
        // Empty-label node #32
        g.nodes.push(SceneNode {
            id: 32,
            parent_id: None,
            text: "".into(),
            content_desc: "".into(),
            resource_id: "blank".into(),
            bounds: Rect { left: 100, top: 1000, right: 300, bottom: 1100 },
            z_order: 1,
            clickable: true,
            editable: false,
            is_password: false,
            visible: true,
        });

        // P1-7: element_id with substring expected_label "取消" vs node #1 "取消关注" MUST fail!
        let sub_err = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: Some(1),
                    expected_label: "取消".into(),
                    container_anchor: None,
                },
                required_display_id: 1,
            },
            &g,
            0x2222,
        );
        assert!(matches!(sub_err, Err(GroundingError::NotFound(_))));

        // P1-7: element_id with non-empty expected_label against empty node label MUST fail!
        let empty_err = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: Some(32),
                    expected_label: "确定".into(),
                    container_anchor: None,
                },
                required_display_id: 1,
            },
            &g,
            0x2222,
        );
        assert!(matches!(empty_err, Err(GroundingError::NotFound(_))));

        // P1-7: non-clickable header + clickable button with same label resolves to clickable #31!
        let resolved = anchor_target(
            RawIntent {
                target: TargetSpec {
                    element_id: None,
                    expected_label: "设置".into(),
                    container_anchor: None,
                },
                required_display_id: 1,
            },
            &g,
            0x2222,
        )
        .expect("clickable button must win over non-clickable header");
        assert_eq!(resolved.node_id(), 31);
    }

    #[test]
    fn multi_candidate_occlusion_avoids_greedy_order_failure_and_dhash_rejects_offscreen() {
        // Button 100..500 x 300..400 (width 400, height 100).
        // Occluder 1 sits in the middle-right (260..340), leaving left (100..260, w=160) > right (340..500, w=160) -> tie,
        // make left slightly larger: occluder 1 at 280..360 leaves left 100..280 (w=180) and right 360..500 (w=140).
        // Greedy would pick left (w=180) and discard right (w=140)!
        // Then Occluder 2 covers left (100..280) completely -> greedy returned None even though right (360..500) is 100% visible!
        let target = Rect { left: 100, top: 300, right: 500, bottom: 400 };
        let occ1 = (Rect { left: 280, top: 300, right: 360, bottom: 400 }, 5);
        let occ2 = (Rect { left: 100, top: 300, right: 280, bottom: 400 }, 5);
        let safe = compute_occlusion_safe_rect(target, 1, &[occ1, occ2], 1080, 2400, 96, 120)
            .expect("multi-candidate subtraction must keep unoccluded right strip");
        let (cx, cy) = safe.center();
        assert!(cx > 360 && cx < 500, "center x={cx} must lie in unoccluded right strip");
        assert!(cy > 300 && cy < 400);

        // P1-5: Checked Rect arithmetic never overflows even at i32 bounds
        let huge = Rect { left: i32::MIN, top: i32::MIN, right: i32::MAX, bottom: i32::MAX };
        assert!(huge.area() > 0);
        assert_eq!(huge.center(), (0, 0));

        // P1-5: compute_roi_dhash_rgba returns None on invalid or offscreen ROI (no 1x1 clamping!)
        let rgba = vec![128u8; 32 * 32 * 4];
        assert!(compute_roi_dhash_rgba(&rgba, 32 * 4, 32, 32, Rect { left: 50, top: 50, right: 60, bottom: 60 }).is_none());
        assert!(compute_roi_dhash_rgba(&rgba, 32 * 4, 32, 32, Rect { left: 20, top: 20, right: 10, bottom: 30 }).is_none());
        assert!(compute_roi_dhash_rgba(&rgba, 32 * 4, 32, 32, Rect { left: -20, top: -20, right: -5, bottom: -5 }).is_none());
        assert!(compute_roi_dhash_rgba(&rgba, 32 * 4, 32, 32, Rect { left: 0, top: 0, right: 32, bottom: 32 }).is_some());
    }

    #[test]
    fn word_boundary_splitter_never_misfires_and_splits_distinct_per_app_clauses() {
        // Previously "flight" -> Instagram ("ig") and "online" -> LINE ("line")!
        assert!(split_parallel_tasks("Open Chrome and search online flight prices under 1.5k").is_empty());
        assert!(split_parallel_tasks("点击 right button 确认").is_empty());
        assert!(split_parallel_tasks("在抖音里一边看视频一边点赞").is_empty());

        // P1-8: Real multi-app request splits cleanly into distinct per-app instructions!
        let real = split_parallel_tasks("同时在淘宝搜耳机和在京东搜耳机比价");
        assert_eq!(real.len(), 2);
        assert_eq!(real[0].app_key, "taobao");
        assert_eq!(real[0].instruction, "在淘宝搜耳机");
        assert_eq!(real[1].app_key, "jd");
        assert_eq!(real[1].instruction, "在京东搜耳机比价");

        // Punctuation preserves inner "和" objects within each app clause!
        let punct = split_parallel_tasks("同时在淘宝搜耳机和音箱，在京东搜键盘和鼠标");
        assert_eq!(punct.len(), 2);
        assert_eq!(punct[0].instruction, "在淘宝搜耳机和音箱");
        assert_eq!(punct[1].instruction, "在京东搜键盘和鼠标");

        // English "and" separates distinct apps cleanly
        let eng = split_parallel_tasks("Open Amazon for books and open YouTube for reviews");
        assert_eq!(eng.len(), 2);
        assert_eq!(eng[0].app_key, "amazon");
        assert_eq!(eng[0].instruction, "Open Amazon for books");
        assert_eq!(eng[1].app_key, "youtube");
        assert_eq!(eng[1].instruction, "open YouTube for reviews");
    }
}
