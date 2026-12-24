use super::*;

fn route() -> Arc<RouteGeometry> {
    Arc::new(
        RouteGeometry::new(vec![
            GeoPoint {
                latitude_deg: 50.0,
                longitude_deg: 30.0,
            },
            GeoPoint {
                latitude_deg: 50.02,
                longitude_deg: 30.0,
            },
        ])
        .unwrap(),
    )
}

#[test]
fn trusted_gps_then_blind_prediction_updates_state_and_safety() {
    let initial = InitialEstimate {
        position_m: 0.0,
        speed_mps: 10.0,
        position_sigma_m: 10.0,
        speed_sigma_mps: 2.0,
        systematic_drift_m: 0.0,
    };
    let mut estimator = NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    let gps = GpsObservation {
        point: GeoPoint {
            latitude_deg: 50.0001,
            longitude_deg: 30.0,
        },
        elapsed_ms: 1_000,
        position_accuracy_m: Some(5.0),
        speed_mps: Some(10.0),
        speed_accuracy_mps: Some(0.5),
        trust: ObservationTrust::Good,
    };
    let anchored = estimator.tick(1_000, Some(gps)).unwrap();
    assert!(anchored.position_accepted);
    assert!(anchored.speed_accepted);
    assert!(anchored.estimate.systematic_drift_m.abs() < f64::EPSILON);
    let blind = estimator.tick(6_000, None).unwrap();
    assert!(blind.estimate.position_m > anchored.estimate.position_m + 45.0);
    assert!(blind.estimate.systematic_drift_m > 3.5);
}

#[test]
fn obd_reduces_systematic_drift_rate() {
    let initial = InitialEstimate {
        position_m: 0.0,
        speed_mps: 10.0,
        position_sigma_m: 10.0,
        speed_sigma_mps: 2.0,
        systematic_drift_m: 0.0,
    };
    let mut estimator = NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    assert!(estimator.on_vehicle_speed(36.0, 1_000).unwrap());
    let estimate = estimator.tick(2_000, None).unwrap().estimate;
    // Travel before the first accepted OBD reading still uses the estimated-speed allowance.
    assert!((estimate.systematic_drift_m - 1.0).abs() < 0.05);
}

#[test]
fn terrain_observation_updates_position_resets_drift_and_respects_cooldown() {
    let initial = InitialEstimate {
        position_m: 100.0,
        speed_mps: 10.0,
        position_sigma_m: 30.0,
        speed_sigma_mps: 3.0,
        systematic_drift_m: 50.0,
    };
    let mut estimator = NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    // Advance 10 s blindly -> predicted position ~200 m with growing uncertainty and drift.
    let before = estimator.tick(10_000, None).unwrap().estimate;
    assert!(before.systematic_drift_m > 55.0);

    // Terrain match reports 260 m (±40 m): pulls position toward 260 m and clears systematic drift.
    let terrain = TerrainObservation {
        position_m: 260.0,
        sigma_m: 40.0,
        elapsed_ms: 10_500,
    };
    let after = estimator
        .tick_full(10_500, None, None, None, None, None, Some(terrain), false)
        .unwrap()
        .estimate;
    assert!(after.position_m > before.position_m + 20.0);
    assert!(after.systematic_drift_m.abs() < f64::EPSILON);
    assert!(after.position_sigma_m() < before.position_sigma_m());

    // A second terrain reading within the 5 s cooldown is ignored.
    let too_soon = TerrainObservation {
        position_m: 350.0,
        sigma_m: 40.0,
        elapsed_ms: 12_000,
    };
    let during_cooldown = estimator
        .tick_full(12_000, None, None, None, None, None, Some(too_soon), false)
        .unwrap()
        .estimate;
    assert!(during_cooldown.position_m < 290.0);
}

#[test]
fn jam_recovery_relaxes_suspect_jump_gate_only_with_bounded_accuracy() {
    let initial = InitialEstimate {
        position_m: 0.0,
        speed_mps: 10.0,
        position_sigma_m: 120.0,
        speed_sigma_mps: 5.0,
        systematic_drift_m: 0.0,
    };
    // ~400 m ahead along the route: beyond normal 300 m SUSPECT jump cap, inside 600 m recovery cap.
    let suspect_400m = GpsObservation {
        point: GeoPoint {
            latitude_deg: 50.0036,
            longitude_deg: 30.0,
        },
        elapsed_ms: 1_000,
        position_accuracy_m: Some(50.0),
        speed_mps: Some(10.0),
        speed_accuracy_mps: Some(2.0),
        trust: ObservationTrust::Suspect,
    };

    let mut normal = NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    let normal_out = normal
        .tick_full(
            1_000,
            Some(suspect_400m),
            None,
            None,
            None,
            None,
            None,
            false,
        )
        .unwrap();
    assert!(!normal_out.position_accepted);

    let mut recovering = NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    let rec_out = recovering
        .tick_full(
            1_000,
            Some(suspect_400m),
            None,
            None,
            None,
            None,
            None,
            true,
        )
        .unwrap();
    assert!(rec_out.position_accepted);

    // Coarse accuracy (> 150 m) is still rejected even during jam recovery.
    let coarse_suspect = GpsObservation {
        position_accuracy_m: Some(200.0),
        ..suspect_400m
    };
    let mut recovering_coarse =
        NavigationEstimator::new(route(), initial, TravelMode::Car, 0).unwrap();
    let coarse_out = recovering_coarse
        .tick_full(
            1_000,
            Some(coarse_suspect),
            None,
            None,
            None,
            None,
            None,
            true,
        )
        .unwrap();
    assert!(!coarse_out.position_accepted);
}
