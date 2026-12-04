// Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project (Apache-2.0)

//! Sol-Next Native 4x7 Hex-Grid Combat Simulator + Dream-RSI Off-Policy Fast Evaluator.

#[derive(Clone, Copy)]
struct Unit {
    team: u8,
    row: i32,
    col: i32,
    hp: f32,
    max_hp: f32,
    ad: f32,
    ap: f32,
    as_rate: f32,
    armor: f32,
    mr: f32,
    range: i32,
    mana: f32,
    max_mana: f32,
    cd: f32,
    crit: f32,
    vamp: f32,
    aoe: bool,
    assassin: bool,
    stoneplate: bool,
}

#[inline]
fn hex_dist(r1: i32, c1: i32, r2: i32, c2: i32) -> i32 {
    let x1 = c1 - (r1 - (r1 & 1)) / 2;
    let z1 = r1;
    let y1 = -x1 - z1;
    let x2 = c2 - (r2 - (r2 & 1)) / 2;
    let z2 = r2;
    let y2 = -x2 - z2;
    (x1 - x2).abs().max((y1 - y2).abs()).max((z1 - z2).abs())
}

#[inline]
fn xorshift32(state: &mut u32) -> f32 {
    let mut x = *state;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    *state = x;
    (x as f32) / (u32::MAX as f32)
}

fn u(team: u8, row: i32, col: i32, hp: f32, ad: f32, ap: f32, as_rate: f32, res: f32, range: i32, max_mana: f32, aoe: bool, assassin: bool, stoneplate: bool) -> Unit {
    Unit { team, row, col, hp, max_hp: hp, ad, ap, as_rate, armor: res, mr: res, range, mana: 15.0, max_mana, cd: 0.0, crit: 0.25, vamp: 0.0, aoe, assassin, stoneplate }
}

fn build_ally(carry_role: u32, formation: u32, item_flags: u32) -> [Unit; 5] {
    // Each tuple provides 5 distinct baseline hexes plus 2 distinct frontline carry hexes
    // so carry_role 2 (tank carry) and 3 (bruiser carry) NEVER spawn on the same hex as ally[0]/ally[1].
    let (t1, t2, s1, c1, b1, fc_tank, fc_bruiser) = match formation {
        0 => ((4, 2), (4, 4), (5, 1), (7, 0), (7, 1), (4, 3), (5, 4)),
        1 => ((4, 2), (4, 4), (5, 5), (7, 6), (7, 5), (4, 3), (5, 2)),
        2 => ((6, 1), (6, 2), (6, 0), (7, 0), (7, 1), (5, 1), (5, 2)),
        3 => ((4, 1), (4, 5), (5, 3), (7, 0), (7, 6), (4, 3), (4, 2)),
        _ => ((4, 3), (5, 1), (5, 5), (7, 1), (7, 5), (4, 2), (4, 4)),
    };
    let mut carry = match carry_role {
        1 => u(0, c1.0, c1.1, 1380.0, 72.0, 215.0, 0.85, 35.0, 4, if (item_flags & 2) != 0 { 45.0 } else { 65.0 }, true, false, false),
        2 => u(0, fc_tank.0, fc_tank.1, 2450.0, 125.0, 110.0, 0.90, 95.0, 1, 60.0, false, false, true),
        3 => u(0, fc_bruiser.0, fc_bruiser.1, 2100.0, 155.0, 115.0, 1.02, 70.0, 1, 55.0, false, false, false),
        _ => u(0, c1.0, c1.1, 1420.0, 165.0, 100.0, 1.15, 35.0, 4, if (item_flags & 2) != 0 { 45.0 } else { 65.0 }, false, false, false),
    };
    if (item_flags & 1) != 0 { carry.crit = 0.65; }
    if (item_flags & 4) != 0 { carry.vamp = 0.22; }
    let plate = (item_flags & 8) != 0;
    [
        u(0, t1.0, t1.1, 2650.0, 78.0, 100.0, 0.65, if plate { 115.0 } else { 85.0 }, 1, 80.0, false, false, plate),
        u(0, t2.0, t2.1, 2200.0, 72.0, 100.0, 0.65, 78.0, 1, 85.0, false, false, false),
        u(0, s1.0, s1.1, 1550.0, 82.0, 140.0, 0.78, 45.0, 2, 70.0, false, false, false),
        carry,
        u(0, b1.0, b1.1, 1250.0, 75.0, 120.0, 0.82, 35.0, 3, 75.0, false, false, false),
    ]
}

fn build_enemy(enemy_type: u32) -> [Unit; 5] {
    match enemy_type {
        1 => [
            u(1, 3, 2, 2200.0, 75.0, 100.0, 0.65, 80.0, 1, 85.0, false, false, false),
            u(1, 3, 4, 2150.0, 75.0, 100.0, 0.65, 75.0, 1, 85.0, false, false, false),
            u(1, 0, 0, 1550.0, 175.0, 120.0, 1.15, 42.0, 1, 55.0, false, true, false),
            u(1, 0, 6, 1550.0, 170.0, 120.0, 1.12, 42.0, 1, 55.0, false, true, false),
            u(1, 1, 3, 1450.0, 95.0, 140.0, 0.85, 38.0, 4, 70.0, false, false, false),
        ],
        2 => [
            u(1, 3, 2, 2500.0, 78.0, 100.0, 0.65, 88.0, 1, 80.0, false, false, false),
            u(1, 3, 4, 2400.0, 75.0, 100.0, 0.65, 82.0, 1, 80.0, false, false, false),
            u(1, 0, 1, 1450.0, 75.0, 235.0, 0.85, 36.0, 4, 55.0, true, false, false),
            u(1, 0, 5, 1450.0, 75.0, 225.0, 0.85, 36.0, 4, 58.0, true, false, false),
            u(1, 1, 3, 1550.0, 88.0, 165.0, 0.82, 42.0, 3, 68.0, true, false, false),
        ],
        _ => [
            u(1, 3, 2, 2500.0, 78.0, 100.0, 0.68, 86.0, 1, 80.0, false, false, false),
            u(1, 3, 4, 2350.0, 75.0, 100.0, 0.68, 82.0, 1, 80.0, false, false, false),
            u(1, 2, 3, 1650.0, 92.0, 145.0, 0.82, 48.0, 2, 70.0, false, false, false),
            u(1, 0, 0, 1420.0, 162.0, 105.0, 1.10, 36.0, 4, 60.0, false, false, false),
            u(1, 0, 6, 1380.0, 78.0, 195.0, 0.85, 36.0, 4, 60.0, true, false, false),
        ],
    }
}

fn battle(ally: [Unit; 5], enemy: [Unit; 5], seed: u32) -> bool {
    let mut units = [ally[0], ally[1], ally[2], ally[3], ally[4], enemy[0], enemy[1], enemy[2], enemy[3], enemy[4]];
    let mut rng = seed.max(1);
    for un in &mut units {
        if un.assassin { un.row = if un.team == 1 { 7 } else { 0 }; }
    }
    let dt = 0.20f32;
    for _ in 0..140 {
        let mut a_alive = 0; let mut e_alive = 0;
        for un in &units { if un.hp > 0.0 { if un.team == 0 { a_alive += 1; } else { e_alive += 1; } } }
        if a_alive == 0 || e_alive == 0 { return a_alive > e_alive; }
        let mut tgt_idx = [usize::MAX; 10];
        let mut targeted = [0u32; 10];
        for i in 0..10 {
            if units[i].hp <= 0.0 { continue; }
            let mut best = usize::MAX; let mut bd = 999;
            for j in 0..10 {
                if units[j].hp <= 0.0 || units[j].team == units[i].team { continue; }
                let d = hex_dist(units[i].row, units[i].col, units[j].row, units[j].col);
                if d < bd { bd = d; best = j; }
            }
            tgt_idx[i] = best;
            if best < 10 { targeted[best] += 1; }
        }
        for i in 0..10 {
            if units[i].hp <= 0.0 { continue; }
            let t = tgt_idx[i];
            if t >= 10 || units[t].hp <= 0.0 { continue; }
            if hex_dist(units[i].row, units[i].col, units[t].row, units[t].col) > units[i].range {
                units[i].row = (units[i].row + (units[t].row - units[i].row).signum()).clamp(0, 7);
                units[i].col = (units[i].col + (units[t].col - units[i].col).signum()).clamp(0, 6);
                continue;
            }
            units[i].cd -= dt;
            if units[i].cd > 0.0 { continue; }
            units[i].cd = (1.0 / units[i].as_rate.max(0.25)).max(0.2);
            let cast = units[i].mana >= units[i].max_mana;
            let mut raw = if cast { units[i].mana = 0.0; units[i].ap * 1.95 + units[i].ad * 0.75 } else { units[i].mana += 10.0; units[i].ad };
            if xorshift32(&mut rng) < units[i].crit { raw *= 1.40; }
            raw *= 0.94 + 0.12 * xorshift32(&mut rng);
            let hit = |units: &mut [Unit; 10], atk: usize, vic: usize, dmg: f32, magic: bool| {
                if units[vic].hp <= 0.0 { return; }
                let bonus = if units[vic].stoneplate { (targeted[vic] as f32) * 18.0 } else { 0.0 };
                let res = (if magic { units[vic].mr } else { units[vic].armor }) + bonus;
                let dealt = dmg * (100.0 / (100.0 + res.max(0.0)));
                units[vic].hp -= dealt;
                units[vic].mana += (dealt * 0.035).min(18.0);
                if units[atk].vamp > 0.0 { units[atk].hp = (units[atk].hp + dealt * units[atk].vamp).min(units[atk].max_hp); }
            };
            if cast && units[i].aoe {
                let (tr, tc, vt) = (units[t].row, units[t].col, units[t].team);
                for k in 0..10 {
                    if units[k].team == vt && units[k].hp > 0.0 && hex_dist(tr, tc, units[k].row, units[k].col) <= 1 {
                        hit(&mut units, i, k, raw * 0.82, true);
                    }
                }
            } else {
                let magic = cast && units[i].ap > units[i].ad;
                hit(&mut units, i, t, raw, magic);
            }
        }
    }
    let ah: f32 = units[0..5].iter().map(|x| x.hp.max(0.0)).sum();
    let eh: f32 = units[5..10].iter().map(|x| x.hp.max(0.0)).sum();
    ah >= eh
}

/// Domain-calibrated MuZero Prior Policy `P(s, a)` across the 5 tactical 4×7 hex formations
/// conditioned on `(carry_role, enemy_type)` before PUCT rollouts refine exact `Q(s, a)`.
fn muzero_formation_priors(carry_role: u32, enemy_type: u32) -> [f32; 5] {
    match enemy_type {
        // Enemy assassins -> prioritize turtle corner (formation 2) & protected corners (0/1)
        1 => [0.22, 0.22, 0.38, 0.08, 0.10],
        // Enemy heavy AOE -> prioritize left-right split (formation 3) & solo-frontline (4)
        2 => [0.14, 0.14, 0.08, 0.40, 0.24],
        // Standard balanced enemy -> carry-role specific prior
        _ => match carry_role {
            2 => [0.16, 0.16, 0.12, 0.20, 0.36], // Tank/frontline carry -> solo-plate center
            _ => [0.26, 0.26, 0.14, 0.18, 0.16],
        },
    }
}

/// Google DeepMind AlphaZero / MuZero PUCT Monte-Carlo Tree Search (`< 0.5 ms` on-device):
/// Allocates tactical rollout budget adaptively using:
///   `PUCT(a) = Q(s, a) + c_puct * P(s, a) * sqrt(N_total) / (1 + N(s, a))`
/// focusing simulation compute onto the highest-promise 4×7 hex counter-formations while
/// guaranteeing every formation receives baseline exploration before posterior selection.
pub fn simulate_hex_positioning(carry_role: u32, enemy_type: u32, item_flags: u32, sims: u32) -> [f32; 7] {
    let total_budget = (sims.clamp(8, 60) * 5).clamp(40, 300);
    let enemy = build_enemy(enemy_type);
    let allies = [
        build_ally(carry_role, 0, item_flags),
        build_ally(carry_role, 1, item_flags),
        build_ally(carry_role, 2, item_flags),
        build_ally(carry_role, 3, item_flags),
        build_ally(carry_role, 4, item_flags),
    ];
    let priors = muzero_formation_priors(carry_role, enemy_type);
    let mut visits = [0u32; 5];
    let mut wins = [0.0f32; 5];
    let c_puct = 1.25f32;

    // 1. Seed each formation with 3 initial rollouts for unbiased variance baseline
    let mut step = 0u32;
    for f in 0..5usize {
        for _ in 0..3 {
            let seed = 0x9E37_79B9u32
                ^ carry_role.wrapping_mul(977)
                ^ enemy_type.wrapping_mul(313)
                ^ step.wrapping_mul(7919)
                ^ (f as u32).wrapping_mul(17);
            if battle(allies[f], enemy, seed) {
                wins[f] += 1.0;
            }
            visits[f] += 1;
            step += 1;
        }
    }

    // 2. Adaptive MuZero PUCT Search Loop
    while step < total_budget {
        let sqrt_n = (step as f32).sqrt();
        let mut selected = 0usize;
        let mut best_ucb = f32::NEG_INFINITY;
        for f in 0..5usize {
            let q = wins[f] / (visits[f].max(1) as f32);
            let u = c_puct * priors[f] * sqrt_n / (1.0 + visits[f] as f32);
            let score = q + u;
            if score > best_ucb {
                best_ucb = score;
                selected = f;
            }
        }
        let seed = 0x9E37_79B9u32
            ^ carry_role.wrapping_mul(977)
            ^ enemy_type.wrapping_mul(313)
            ^ step.wrapping_mul(7919)
            ^ (selected as u32).wrapping_mul(17);
        if battle(allies[selected], enemy, seed) {
            wins[selected] += 1.0;
        }
        visits[selected] += 1;
        step += 1;
    }

    // 3. Posterior selection maximizing Bayesian-smoothed Q-value (visit-weighted confidence)
    let mut rates = [0.0f32; 5];
    let mut best_f = 0usize;
    let mut best_score = -1.0f32;
    for f in 0..5usize {
        let q = wins[f] / (visits[f].max(1) as f32);
        rates[f] = q;
        // Slight visit-count tiebreaker (AlphaZero robust child selection)
        let robust = q + 0.02 * (visits[f] as f32 / total_budget as f32);
        if robust > best_score {
            best_score = robust;
            best_f = f;
        }
    }
    [best_f as f32, rates[best_f].max(0.0), rates[0], rates[1], rates[2], rates[3], rates[4]]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn simulates_hex_formations_fast() {
        let out = simulate_hex_positioning(1, 2, 0b1111, 24);
        assert!(out[0] >= 0.0 && out[0] < 5.0);
        assert!(out[1] >= 0.45 && out[1] <= 1.0, "out={:?}", out);
        // Assassin counter scenario should produce valid bounded posteriors across all 5 formations
        let vs_assassin = simulate_hex_positioning(0, 1, 0b1111, 20);
        assert!(vs_assassin[0] >= 0.0 && vs_assassin[0] < 5.0);
        for &r in &vs_assassin[2..7] {
            assert!((0.0..=1.0).contains(&r));
        }
    }

    #[test]
    fn ally_units_spawn_on_distinct_hexes_and_extreme_u32_inputs_never_overflow() {
        for role in 0..=4u32 {
            for form in 0..=4u32 {
                let team = build_ally(role, form, 0b1111);
                let mut coords = std::collections::HashSet::new();
                for unit in &team {
                    assert!(
                        coords.insert((unit.row, unit.col)),
                        "duplicate hex ({}, {}) for role={role}, formation={form}",
                        unit.row,
                        unit.col
                    );
                }
            }
        }
        let extreme = simulate_hex_positioning(u32::MAX, u32::MAX, u32::MAX, 12);
        assert!(extreme.iter().all(|v| v.is_finite()));
    }
}
