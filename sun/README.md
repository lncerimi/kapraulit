# Sun & Lighting Planner

A single self-contained page (`index.html`) for planning photo shoots by sun position: pick a spot, a date,
scrub through the day, and see sun bearing/altitude, light phase, approximate color temperature, shadow
direction/length, and how the light relates to your camera heading. Works on a phone, dark by default.

- No build step, no API keys. Leaflet 1.9.4 (pinned, SRI) + OpenStreetMap tiles; place search via Nominatim only when you press Go.
- All solar math and time-zone lookup run locally. If Leaflet or tiles fail to load, every number still works
  and an offline sky dial replaces the map.
- State is in the URL hash (`#ll=lat,lon&d=YYYY-MM-DD&t=HHMM&cam=deg[&tz=…&hzE=…&hzW=…&h=…]`); the Share button copies it.

## Engine
- Solar position: NOAA Solar Calculator / Meeus low-precision algorithm. Verified against PyEphem (VSOP87):
  max error 0.020° altitude / 0.034° azimuth from 1700–2400, sunrise within ±3 s.
  (SunCalc was evaluated and rejected: it drifts 0.2° today and 3–9° by 1700/2400.)
- Azimuth: compass bearing, 0° = true north, clockwise. The internal atan2 is south-based; converted with +180°.
- Phases are altitude thresholds, all in one `T` constant in the `solar-core` script.
- Time zone: offline 0.25° grid derived from timezone-boundary-builder (ODbL, © OpenStreetMap contributors),
  then nearest zone city within 300 km, then nautical offset. DST from the browser's tz database. Overridable.

## Cinematic exposure
Live shutter / ISO / aperture / ND / white-balance suggestions for video, following the 180° shutter rule
(1/(2×fps)) at base ISO and your preferred aperture, with ND absorbing extra light. In low light it opens the iris,
then raises ISO, then goes to a 360° shutter, and flags anything still underexposed. Scene brightness is a clear-sky
estimate from sun altitude (sunny-16 ≈ EV15 at high sun, ≈ EV12 at sunset), minus 3 stops in open shade and 2 for
exposing a backlit face. Presets: cinema camera, mirrorless log/standard, phone (fixed aperture).

## Field tools
- Lens: focal length, sensor (full frame, Super 35, APS-C, MFT, 1-inch, phone 35mm-equivalent), frame aspect and tilt
  set the map wedge and an exact sun-in-frame / flare-risk check (rectilinear projection).
- Phone compass: follows the back camera's heading and tilt from device orientation, corrected from magnetic to true
  with an embedded World Magnetic Model (WMM2025, valid 2025–2030; matches NOAA's reference to <0.0001°).
- Red night-vision theme, keep-screen-on (Wake Lock API), live "now · next event in N min" countdown.
- Exposure: sky/surroundings presets (haze, thin cloud, overcast, snow/sand) and one-tap calibration from a real exposure.

## Sunrise / sunset sky forecast
Scores each sunrise and sunset (0–100: Poor, Fair, Good, Great, Epic, plus "Clear" for cloudless) from the free,
keyless Open-Meteo forecast (16 days). One request fetches five points: overhead, and 80 km / 250 km toward the
sunrise and sunset azimuths. High/mid cloud overhead is the canvas (best around 30–60 %); low cloud toward the sun
blocks the light; rain, haze and low cloud overhead reduce the score. Shown as two tiles, a 16-day strip (tap a day
to plan it) and a chip on the map. A heuristic, not a measurement. Requires network; in the claude.ai artifact the
request is blocked and the card says so. Weather data by Open-Meteo.com (CC BY 4.0).

## Tests
`tests/acceptance.js` runs the shipped `solar-core` script under Node:
`node tests/acceptance.js index.html tests/ref.json` (regenerate `ref.json` with `tests/ref.py`, needs `ephem`).
`tests/grid.py` regenerates the time-zone grid (needs `timezonefinder`).

## Roadmap (not in v1)
- Terrain/obstruction horizon from elevation data (v1 has a manual morning/evening horizon-angle input).
- Moon phase, moonrise/set, Milky Way core position.
- Saved/named locations; side-by-side comparison of spots.
- Reverse solving: which date the sun rises/sets at a given azimuth (Manhattanhenge).
- Weather, cloud, air quality.
- AR camera overlay.
