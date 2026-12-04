// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! 2nd-Order Innovation-Damped Kalman Motion Lead Predictor for 120Hz System-0 Embodied Control.

#[derive(Clone, Copy, Debug)]
pub struct KinematicLead {
    pub lead_x: f32,
    pub lead_y: f32,
    pub vx: f32,
    pub vy: f32,
    pub ax: f32,
    pub ay: f32,
}

/// Given recent observations `[x0, y0, t0_ms, x1, y1, t1_ms, ...]`, estimate damped velocity
/// & acceleration and predict lead coordinates `lead_ms` into the future.
pub fn predict_lead_2nd_order(samples: &[f32], lead_ms: f32) -> KinematicLead {
    let valid: Vec<(f32, f32, f32)> = samples
        .chunks_exact(3)
        .filter_map(|c| {
            let (x, y, t) = (c[0], c[1], c[2]);
            if x.is_finite() && y.is_finite() && t.is_finite() {
                Some((x, y, t))
            } else {
                None
            }
        })
        .collect();

    let n = valid.len();
    if n == 0 {
        return KinematicLead { lead_x: 0.0, lead_y: 0.0, vx: 0.0, vy: 0.0, ax: 0.0, ay: 0.0 };
    }
    let (last_x, last_y, _) = valid[n - 1];
    if n == 1 {
        return KinematicLead {
            lead_x: last_x.clamp(0.0, 999.0),
            lead_y: last_y.clamp(0.0, 999.0),
            vx: 0.0,
            vy: 0.0,
            ax: 0.0,
            ay: 0.0,
        };
    }

    let mut vx = 0.0f32;
    let mut vy = 0.0f32;
    let mut ax = 0.0f32;
    let mut ay = 0.0f32;
    let mut prev_vx = 0.0f32;
    let mut prev_vy = 0.0f32;

    for i in 1..n {
        let (x0, y0, t0) = valid[i - 1];
        let (x1, y1, t1) = valid[i];
        let raw_dt = (t1 - t0) / 1000.0;
        let dt = if raw_dt.is_finite() { raw_dt.clamp(0.004, 0.25) } else { 0.016 };
        let dx_div = (x1 - x0) / dt;
        let dy_div = (y1 - y0) / dt;
        let raw_vx = if dx_div.is_finite() { dx_div.clamp(-2500.0, 2500.0) } else { 0.0 };
        let raw_vy = if dy_div.is_finite() { dy_div.clamp(-2500.0, 2500.0) } else { 0.0 };
        if i == 1 {
            vx = raw_vx;
            vy = raw_vy;
        } else {
            vx = 0.55 * vx + 0.45 * raw_vx;
            vy = 0.55 * vy + 0.45 * raw_vy;
            let raw_ax_div = (vx - prev_vx) / dt;
            let raw_ay_div = (vy - prev_vy) / dt;
            let raw_ax = if raw_ax_div.is_finite() { raw_ax_div.clamp(-2500.0, 2500.0) } else { 0.0 };
            let raw_ay = if raw_ay_div.is_finite() { raw_ay_div.clamp(-2500.0, 2500.0) } else { 0.0 };
            ax = if vx * prev_vx < -400.0 { 0.0 } else { 0.65 * ax + 0.35 * raw_ax };
            ay = if vy * prev_vy < -400.0 { 0.0 } else { 0.65 * ay + 0.35 * raw_ay };
        }
        prev_vx = vx;
        prev_vy = vy;
    }

    let safe_lead_ms = if lead_ms.is_finite() { lead_ms } else { 0.0 };
    let dt_lead = (safe_lead_ms / 1000.0).clamp(0.0, 0.25);
    let a_trust = if n >= 4 { 0.60 } else { 0.0 };
    let raw_lx = last_x + vx * dt_lead + 0.5 * ax * dt_lead * dt_lead * a_trust;
    let raw_ly = last_y + vy * dt_lead + 0.5 * ay * dt_lead * dt_lead * a_trust;
    let lx = if raw_lx.is_finite() { raw_lx.clamp(0.0, 999.0) } else { last_x.clamp(0.0, 999.0) };
    let ly = if raw_ly.is_finite() { raw_ly.clamp(0.0, 999.0) } else { last_y.clamp(0.0, 999.0) };
    KinematicLead { lead_x: lx, lead_y: ly, vx, vy, ax, ay }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn predicts_linear_target_lead_accurately() {
        // Moving right at +500 units/s for 4 frames (20ms apart)
        let samples = [
            100.0, 200.0, 0.0,
            110.0, 200.0, 20.0,
            120.0, 200.0, 40.0,
            130.0, 200.0, 60.0,
        ];
        let p = predict_lead_2nd_order(&samples, 40.0);
        assert!((p.vx - 500.0).abs() < 5.0, "vx={}", p.vx);
        assert!((p.lead_x - 150.0).abs() < 2.0, "lead_x={}", p.lead_x);
    }

    #[test]
    fn skips_non_finite_samples_and_sanitizes_nan_lead() {
        let samples = [
            100.0, 200.0, 0.0,
            f32::NAN, 200.0, 10.0,
            120.0, 200.0, 40.0,
            f32::INFINITY, f32::NEG_INFINITY, 50.0,
        ];
        let p = predict_lead_2nd_order(&samples, f32::NAN);
        assert!(p.lead_x.is_finite() && p.lead_y.is_finite());
        assert!(p.vx.is_finite() && p.vy.is_finite());
        assert!((p.lead_x - 120.0).abs() < 1e-3);

        let all_nan = [f32::NAN, f32::NAN, 0.0];
        let z = predict_lead_2nd_order(&all_nan, 20.0);
        assert_eq!(z.lead_x, 0.0);
        assert_eq!(z.lead_y, 0.0);
    }
}
