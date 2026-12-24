# Navigation and positioning

> Detailed reference. For easy steps, see the [guide](../navigation.md) or the [glossary](../glossary.md).

## How it works

The whole navigation state is one number, `s` — metres travelled along the route polyline.
Constraining the car to the route removes cross-track error and heading drift entirely; the
remaining along-track drift is repeatedly corrected by landmarks.

```text
 GPS / NET / FUSED ─► TrustClassifier ─► GOOD / SUSPECT / BAD ──┐
 GnssStatus + AGC ──┘  (spoof & jam)                            │
 rotation vector,  ─► heading, vertical yaw rate, gyro bias,    │
 gyro, lin. accel      MotionDetector (stop / resume)           │
 OBD-II car speed ──► replaces the speed estimate (optional)    │
 barometer ─────────► height trace for terrain matching         │
                                                                ▼
                 NavigationEngine.tick() every 500 ms: route cursor s
                 GPS usable → project fix onto route (smoothed)
                 else       → selected fallback: dead reckoning, cell towers, or hybrid
                 hybrid corrections: turn-hold + gyro confirm, turn-signature matching,
                 compass snap, stop-at-signal snap, terrain (barometer ↔ route heights),
                 network band / catch-up / pull-back
                 deviation: GPS off-route, U-turn, missed turn, network off-route
```

| Component                | File                                               | What it does                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| ------------------------ | -------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Trust classifier         | `core/.../gnss/TrustClassifier.kt`                 | Hard checks (BAD): invalid coordinates, mock, implausible altitude, >150 km/h, accuracy, clock skew, impossible jump, duplicate time, frozen coordinates, hard jamming, no satellites. Valid positions are accepted worldwide. Soft checks (SUSPECT): accuracy jump, speed ≠ displacement, disagreement with network fix, weak jamming, few sats, low C/N0, **flat C/N0 across satellites** (spoofer signature), **overpowering mean C/N0 (>48 dB-Hz across ≥4 used sats)**, **vertical altitude jump**, **GPS motion while fresh IMU reports standstill**, and GPS bearing vs. compass.                                                                    |
| Jam detector             | `TrustClassifier.kt` (`JamDetector`)               | AGC hysteresis: enter < −12 dB, leave after 15 s > −8 dB. Re-injects A-GPS data on recovery.                                                                                                                                                                                                                                                                                                                                                                                                      |
| Motion detector          | `core/.../imu/MotionDetector.kt`                   | Stop = quiet accelerometer (mean & σ) or quiet gyro for 1.5 s; resume after 0.7 s of vibration; speed ramps 0.15→1 over 8 s after a stop. Integrates vertical yaw rate for turns.                                                                                                                                                                                                                                                                                                                 |
| Speed                    | `core/.../speed/Speed.kt`                          | Inverse-variance fusion of last GPS speed (σ grows with age), route prior (speed limit × learned driver ratio, or router's modelled speed), and **network speed** from a weighted linear regression of route-projected cell/Wi-Fi fixes. Speed caps near traffic signals / speed bumps.                                                                                                                                                                                                           |
| Engine                   | `core/.../nav/NavigationEngine.kt`                 | Main loop, turn hold, corrections, deviation offers, uncertainty (`25 + 0.08·distance`, or `0.02·distance` with OBD-II speed, capped 350/600 m; tightened to ≤25 m on gyro-confirmed turn snaps), segment/step-aware ETA, speed-aware and chained voice announcements.                                                                                                                                                                                                                          |
| Native navigation core   | `native/nav-core/`, `native/nav-jni/`              | Rust GPS trust firewall, AGC jamming hysteresis, route projection, network/cell reachability gating, weighted speed regression and inverse-variance speed fusion, plus `[s, speed]` covariance with Joseph updates (including NIS-gated barometric terrain updates and jam-recovery pre-filter jump relaxation while keeping Kalman NIS gates unchanged), innovation gating and a separate systematic-drift safety allowance. Blind-U-turn detection runs alongside native ticks too. Android uses these native decisions through opaque JNI handles; JVM replay keeps Kotlin implementations for parity testing. |
| Car speed (OBD-II)       | `core/.../obd/Elm327.kt`, `app/.../obd/ObdLink.kt` | Reads vehicle speed (PID `010D`) 5× per second from a paired Bluetooth ELM327 adapter. While fresh it replaces the speed guess; a GPS/OBD scale factor is learned while GPS is trusted.                                                                                                                                                                                                                                                                                                           |
| Terrain matching         | `core/.../nav/ElevationMatcher.kt`                 | Keeps the last 1.5 km of (odometer, barometric height) and slides it along the route's elevation profile, trying odometer scales 0.75–1.35. Only a clear fit counts: ≥ 4 m relief, ≤ 2.5 m RMS misfit, and every other position ≥ 1.8× worse. It snaps the marker there (never across an unconfirmed turn) or confirms it, and shrinks the uncertainty.                                                                                                                                           |
| Network gate             | `core/.../nav/NetworkTracker.kt`                   | Feasibility gate for network fixes (reachable at 150 km/h) with re-anchoring.                                                                                                                                                                                                                                                                                                                                                                                                                     |
| Android glue             | `app/`                                             | `SensorHub` (LocationManager, GnssStatus, GnssMeasurements/AGC, sensors), `OsrmRouter`, foreground `NavService`, TTS, Compose + MapLibre UI.                                                                                                                                                                                                                                                                                                                                                      |
| Offline cell positioning | `core/.../cells/Cells.kt`, `app/.../cells/`        | Scans visible cells (LTE/GSM/UMTS/NR) every 5 s, looks them up in an on-device SQLite tower database and computes a weighted-centroid fix (serving cell, signal strength and cell size as weights; outlier towers dropped; LTE timing advance bounds single-cell accuracy). Works without Google services or internet, and is immune to GNSS jamming. Fixes enter the engine as `CELL` and stand in for network location.                                                                         |

## Turn hold — the key trick

When the dead-reckoned marker reaches the next real turn (≥ 35°) it is parked 5 m before it.
It is released when the **gyro confirms the turn** (same direction, ≥ 60 % of the angle) → snap
to turn + 20 m (and tighten dead-reckoning drift to ≤ 25 m); when two good network fixes are clearly past the turn; after a timeout; or — if
you drive on without turning — a "missed turn" reroute countdown starts. Independently, any clear
gyro turn is matched against route turns 400 m behind … 300 m ahead (turn-signature map matching),
abstaining (`turn_match_ambiguous`) when two same-direction candidate turns match the measured angle
similarly and neither is clearly closer than the other.

## Car speed and hills

Two optional inputs make dead reckoning much more accurate (**Settings → General → Car speed and hills**):

- **OBD-II adapter.** A cheap Bluetooth ELM327 dongle in the car's diagnostic socket (under the dashboard,
  every petrol car since ~2001 and diesel since ~2004). Pair it in the phone's Bluetooth settings, switch
  on _Car speed from OBD-II adapter_, pick it and tap _Test connection_ (ignition on).

  The app then connects
  when a car trip starts, reads the speed 5× a second and reconnects by itself; the status pill shows
  _Estimated + car speed_. Only the standard speed request is sent: nothing is written to the car. Classic
  Bluetooth adapters work; BLE-only ones do not. Android 12+ asks for the _Nearby devices_ permission.
- **Barometer + road heights.** Phones with a barometer measure height changes to well under a metre.
  With a routing pack built with `--elevation`, the engine compares them with the route's hills and
  corrects the position every few seconds on hilly roads (flat roads give no correction by design).

Both are recorded in trip recordings (`V` and `B` lines), so the replay tool reproduces them.

## Walking without GPS

On foot the engine replaces the car speed model with the phone's **step detector**: speed = steps
per second × stride, and the stride (0.72 m to start) is learned while GPS is trusted. Car-only
corrections are off (turn hold, gyro turn matching, compass snap, U-turn and missed-turn detection,
traffic-signal and speed-bump rules — they assume a phone fixed in a car holder), off-route and
arrival distances are tighter (`Tuning.forWalking()`), and maneuvers are announced at 150 / 50 / 15 m.

Cell-tower and network corrections apply when the Hybrid fallback is selected. Step counting needs the _Physical activity_
permission (asked when choosing _Walk_); without it or without a step sensor, a 1.3 m/s pace is
assumed while the phone is moving. Walk recordings contain the steps, so the replay tool works for them too.

Usage: search for the **From** and **To** addresses in the route panel, or long-press the map to
choose a destination. The proposed route is drawn on the map as soon as its start and destination
are known; review it, then tap **Start**.

The current trusted position is used when **From** is not
changed. Planning uses GOOD GPS up to 5 seconds old, otherwise network/cell location up to 30 seconds
old; expired or future-dated fixes cannot supply an automatic start. A manual start takes precedence.

If there is no fresh automatic position, search for the starting address or pan the
crosshair onto your position and tap **Start here** first. Tap the status pill for
positioning diagnostics (satellites, spoofing reasons, cells, _Simulate GPS loss_, trip log); the gear
opens **Settings**.

Its four expandable groups keep common controls separate from maps, cell-tower
data and advanced tools. **General → Navigation without GPS** selects dead reckoning only, cell-tower
positions only (held between scans), or the recommended hybrid that dead-reckons continuously and
uses cell/network fixes to constrain drift.
Trusted GPS remains preferred in all three modes.

Each group starts with a short explanation; the map group also distinguishes routing packs (which
calculate routes) from map packs (which draw streets).

Pack imports can be cancelled during extraction
and validation.
Once replacement starts, it finishes or rolls back to the previous pack, and reports
the actual result. A new import waits until cleanup finishes. Routing, map matching and address
search retain their pack resources until each operation completes, before replacement can close them.

The map opens at the phone's last GPS position (spoofed or out-of-area fixes are ignored) or, if set in
**Settings → General → Starting map view**, at a fixed place (typed coordinates, your position or the map centre).

**Settings → General → Navigation without GPS → Vibration** disables both navigation
vibrations and app tap feedback.
The preference is saved, applies immediately and cancels active
navigation vibrations; it remains visible even on devices without a vibrator. When enabled, tap
feedback still follows Android's touch-feedback setting. Vibration service calls run off the UI thread.

The interface and voice follow the phone's language (Ukrainian, English or Russian) unless changed in
**Settings → General → Language**. The light/dark theme follows the phone unless changed in
**Settings → General → Theme** (phone default, light or dark); the map style follows the same choice.

Spoken directions can be disabled under
**Settings → General → Navigation without GPS**. The phone vibrates as well, with a different
pattern for an upcoming turn (one buzz), the turn itself (two), leaving the route (three short), GPS lost
(long + short), GPS back, a new route and arrival, so alerts can be told apart without looking.
Turn that off with
**Vibrate on turns and alerts** in the same group. Start, Stop, the Car/Walk selector and choosing a destination
also give a short tap of feedback, following the phone's touch-feedback setting.

Map and settings layouts adapt to portrait and landscape.
Map panels scroll when text does not fit, preserving space for zoom controls; long position labels
shorten to keep History and Settings accessible, including with enlarged system text. In short windows,
map warnings and controls scroll separately from the route panel; the compass stays clear of the zoom buttons.

Action buttons, travel modes, legends and trip statistics wrap to the next line when needed. Settings,
address search and the trip log keep content above the keyboard, and the setup and log control panels
limit their height so the main content remains reachable.
System font scaling is preserved.

Search and saved places use a side pane only when the landscape window can fit a 320 dp pane
(increased with the system font scale) while leaving at least 60% of the width for the map.
Narrower windows use the full-screen search/bookmark view and the bottom route panel.
Bookmark filters and navigation actions have separately scrollable height limits so they cannot
push results or route details out of a short window. Bookmark content consumes the scaffold's
system insets before adding keyboard padding, avoiding a duplicate bottom gap.
The map control rail respects the status and navigation bars in landscape. Speed and speed-limit
indicators wrap instead of shrinking each other in narrow panels.

For the device verification matrix, see [Responsive UI checks](../responsive_ui.md).

Text trip logs are written to
`files/logs/`, trip recordings to `files/trips/` in app storage. Log writes and trip boundaries share one worker, so queued messages stay with their original trip.
Log files have unique suffixes and buffered writes flush within five seconds (or at rotation/trip end); an abrupt process kill can lose the last buffered lines.
Pending disk-log lines have item and estimated-byte limits; overload omits incoming lines and writes a per-trip `log_omitted` summary. Recording overload instead stops recording while navigation continues; see [storage overload](trips.md#storage-overload).

The in-app trip-log viewer shows timestamps, highlights problems, and can search,
filter, follow, copy or share the latest diagnostic events as a text file.

## Route projection window

Short road segments crossing longitude ±180° use a wrapped longitude displacement in both Kotlin
and Rust. Interpolation and projection stay on that short segment, including clipped windows;
bearings use the same displacement. Native index envelopes remain conservative across the date
line, so an index bound cannot discard a valid nearby crossing. Coordinates returned to Android
remain in `[-180,180]`.

Both the Kotlin replay projector and the Rust Android projector restrict a local match to
`[around - behind, around + ahead]`, clipped to the route length. The boundary segments are
clipped too: a long segment cannot silently move progress outside this interval. A zero-width
window returns that route position, and the behind window permits backward motion. Repeated
vertices and zero-length segments do not require division by zero.

If the local offset exceeds the configured threshold, the existing global fallback may return
a position outside the window, but only if its offset is strictly smaller. This also applies
when a route has just one segment. Equal-distance candidates retain the existing scan-order
tie behavior; this change does not resolve all ambiguity at loops or parallel roads.

## Monotonic timing at the navigation boundary

OBD speed and barometer updates accept only nonnegative elapsed times strictly newer than the
last accepted sample of that stream. Duplicate or delayed samples are ignored; invalid values
do not advance the timestamp. Resetting the elevation matcher also resets its sample clock.
These clocks use elapsed milliseconds, not wall-clock timestamps.

Navigation ticks before the trip start or at/before the previous accepted tick do nothing.
They cannot rewind the integration clock and enlarge the following time step. The existing
five-second integration cap after long pauses remains in place. OBD freshness also remains
unchanged: sample age must be between zero and 2500 ms inclusive; future and expired readings
are not used at that tick. GPS trust classification, IMU timing and ESKF equations are unaffected by these tick guards.

## Barometer gaps and terrain history

Terrain history and matching require a pressure reading whose age is in `0..2000` ms inclusive.
The two-second limit is a conservative continuity policy (ten periods of the app's requested
5 Hz barometer), not a threshold calibrated from real trips. Future-dated pressure cannot be
used for the current travel tick or match. Both APIs require the caller's elapsed time.

An expired reading clears the terrain trace and smoothed height. A gap exceeding two seconds
between accepted pressure samples does the same, even if no navigation ticks ran during the
pause. The next accepted reading initializes smoothing directly and starts a new trace; old
and new distances cannot bridge the missing interval. The last pressure timestamp is retained
on expiry so duplicate or older samples cannot revive it. Explicit reset clears that timestamp.

After recovery, terrain matching must again accumulate its existing minimum sample count and
400 m distance window and pass the unchanged relief, RMS and rival-match gates. This favors
abstaining from terrain corrections during intermittent sensor delivery. Device testing is
still needed to assess how often the continuity policy disables matching in practice.

## Numerical estimator contracts

The native route filter retains a signed along-route velocity internally. Small negative posterior
velocities can result from stationary GPS noise. The Android bridge publishes zero forward speed
for those estimates while retaining the accepted position, covariance, safety radius and GPS
acceptance flags. Non-finite velocity still invalidates the estimate. A negative model velocity is
not independent evidence that the car is reversing.

Native prediction uses continuous white acceleration noise. The `predict` noise argument is a
density in m/s/sqrt(s), with squared density `q` giving velocity variance growth per second:

```text
Q(dt) = q * [[dt³/3, dt²/2], [dt²/2, dt]]
```

This covariance composes across split predictions, so extra callbacks or expiry boundaries cannot
change process noise for the same elapsed interval. The car density is sqrt(2), and walking uses
1/sqrt(2); these preserve the previous velocity-noise growth at the nominal 500 ms tick. Position
noise and predictions at other callback rates intentionally change. These are synthetic regression
settings, not calibrated phone or driving noise densities. The separate distance-proportional
systematic drift allowance remains in place.

Covariance validation uses a scaled determinant when finite variances would overflow their product.
Large valid diagonal or correlated covariances remain usable; non-finite and indefinite candidates
are rejected before publication.

Terrain matching requires an actual competing candidate more than 60 m away before its rival-ratio
gate can establish uniqueness. A clipped or zero-width search with no such comparison abstains.
In particular, relief on a constant grade does not supply position information after mean-height
removal. Existing RMS, relief and turn-crossing gates still apply.

The experimental ESKF also limits each integration substep to 0.05 rad of bias-corrected rotation,
alongside its 20 ms time limit. This bounds artificial covariance damping from its cubic transition
during fast phone rotation. A continuous-time transverse attitude/bias oracle is tested at 5, 20 and
35 rad/s over one second, with a 0.1% relative covariance tolerance across input rates. This test
does not validate the full nonlinear filter or calibrate its uncertainty.

After attitude injection the ESKF transports covariance with the exact right Jacobian
`Jr(a) = I - (1-cos(|a|))/|a|² [a]x + (|a|-sin(|a|))/|a|³ [a]x²`.
Small-angle series avoid cancellation near zero. `ErrorStateEkfJacobianTest` independently
differentiates quaternion composition at zero and selected corrections up to 0.499 rad
(the acceptance limit is 0.5 rad), and nominal propagation in all 15 error coordinates. These checks validate the local derivatives,
not global convergence or real-device uncertainty calibration.

Walking cadence uses only steps at or before the queried time; stride learning queries cadence
at the GPS measurement time rather than its delivery time. The Kotlin OBD fallback learns scale
only after a 3 s speed plateau (range ≤0.5 m/s, gaps ≤1 s), with GPS no more than 250 ms after the
latest wheel-speed sample. This prevents delayed GPS during acceleration from masquerading as
wheel-speed scale error, matching the native estimator's plateau/timing policy.

The six mathematical checks are covered by the temporal-evidence, terrain/vehicle-speed, ESKF
Jacobian/consistency/observability, native geometry/speed/trust and server consensus test suites.
The geometry ensemble compares full segment enumeration with indexed projection/ambiguity on
32 looped routes at latitudes -80°, 0°, 50° and 80°, including repeated and tiny segments; date-line
crossings have separate tests. Periodic terrain must abstain because several locations fit equally
well. Monte Carlo assumptions and reproducible commands are in the
[speed/trust guide](../core/positioning-and-trust.md) and [ESKF consistency guide](eskf-consistency.md).

Calibration still depends on model assumptions: `GPS speed = scale * OBD speed` treats GPS bias as
negligible on the learning plateau. If an unknown additive GPS bias is introduced, equal-speed
observations identify only one combination of scale and bias (the rows `[speed, 1]` have rank one).
Distinct speeds are needed to separate those two parameters. Likewise, stride learning assumes
GPS speed and step cadence describe the same walk, and standstill-based gyro learning assumes the
phone itself is not slowly rotating. GOOD GPS is necessary evidence, not proof of those assumptions.

## Navigation service timing

The foreground service schedules the engine every 500 ms against a monotonic deadline. Work
consumes part of that interval; overruns skip missed deadlines rather than generating catch-up
ticks. Android scheduling can still delay execution, so this is not a hard real-time guarantee.
A non-reference-counted six-hour partial wake lock is renewed every three hours while the service
runs. Acquisition and release are ordered on a control worker, and teardown releases the lease.
The app remains a research prototype, not a safety system.

## Typed route maneuvers

Kotlin `Step` values use `ManeuverType` and nullable `ManeuverModifier` enums. Their explicit
`wireValue` strings preserve the existing routing, recording and desktop-mirror protocols.
Unknown maneuver types or nonempty modifiers reject the route at the input boundary. Missing
or empty modifiers remain absent. Guidance for supported maneuvers is unchanged in all languages.
An invalid recorded route event follows normal malformed-line recovery; other trip events remain readable.
