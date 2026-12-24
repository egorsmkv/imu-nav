//! Conservative barometric terrain-match updates for the route Kalman filter.
//!
//! Terrain relief is independent of wheel/odometry speed error, so an accepted match updates
//! along-route position through the standard Joseph-form NIS gate and clears accumulated
//! systematic drift while preserving speed covariance.

use super::{FilterError, NavigationEstimator};

const MAX_AGE_MS: i64 = 2_000;
const COOLDOWN_MS: i64 = 5_000;
const GPS_FRESH_MS: i64 = 2_500;
const MIN_SIGMA_M: f64 = 15.0;
const MAX_SIGMA_M: f64 = 150.0;
const TERRAIN_NIS_GATE: f64 = 25.0;

/// Confident terrain match produced by comparing barometer height history against route elevation.
#[derive(Clone, Copy, Debug)]
#[cfg_attr(any(test, kani), derive(PartialEq))]
pub struct TerrainObservation {
    pub position_m: f64,
    pub sigma_m: f64,
    pub elapsed_ms: i64,
}

/// Checkpointed with filter state so delayed GNSS replays re-evaluate terrain corrections cleanly.
/// All timestamps are monotonic elapsed milliseconds.
#[derive(Clone, Copy, Debug)]
#[cfg_attr(any(test, kani), derive(PartialEq))]
pub(super) struct TerrainState {
    since: i64,
    last_seen: i64,
    last_used: Option<i64>,
}

impl TerrainState {
    pub(super) const fn new(since: i64) -> Self {
        Self {
            since,
            last_seen: -1,
            last_used: None,
        }
    }
}

impl NavigationEstimator {
    /// Applies a fresh, monotonic terrain match through the NIS-gated position update.
    pub(super) fn apply_terrain(
        &mut self,
        observation: Option<TerrainObservation>,
    ) -> Result<bool, FilterError> {
        let Some(observation) = observation else {
            return Ok(false);
        };
        let now_ms = self.state.elapsed_ms;
        let age_ms = now_ms.saturating_sub(observation.elapsed_ms);
        if observation.elapsed_ms < self.state.terrain_state.since
            || observation.elapsed_ms <= self.state.terrain_state.last_seen
            || !(0..=MAX_AGE_MS).contains(&age_ms)
            || !observation.position_m.is_finite()
            || !(0.0..=self.route.length_m()).contains(&observation.position_m)
            || !observation.sigma_m.is_finite()
            || !(MIN_SIGMA_M..=MAX_SIGMA_M).contains(&observation.sigma_m)
        {
            return Ok(false);
        }
        self.state.terrain_state.last_seen = observation.elapsed_ms;
        if self
            .state
            .last_gps_position_ms
            .is_some_and(|last| now_ms.saturating_sub(last.get()) <= GPS_FRESH_MS)
            || self
                .state
                .terrain_state
                .last_used
                .is_some_and(|last| observation.elapsed_ms.saturating_sub(last) < COOLDOWN_MS)
        {
            return Ok(false);
        }
        let outcome = self.state.filter.update_position(
            observation.position_m,
            observation.sigma_m.max(MIN_SIGMA_M),
            TERRAIN_NIS_GATE,
        )?;
        if outcome.accepted {
            self.state.filter.reset_systematic_drift();
            self.state.terrain_state.last_used = Some(observation.elapsed_ms);
        }
        Ok(outcome.accepted)
    }
}
