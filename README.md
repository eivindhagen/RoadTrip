# RoadTrip

An Android phone app for a round trip between Vancouver, Washington, and Whistler Blackcomb via Seattle. Android 8.0 or newer. The bundled trip works with mobile data off.

## Install and use

Open the debug APK on your Android phone and follow Android’s install prompts. With USB debugging already authorized, `adb install -r app/build/outputs/apk/debug/app-debug.apk` also works. Open **RoadTrip**, tap **Enable GPS**, and grant precise location while using the app. Keep the app in the foreground for guidance.

- **Best** prioritizes nearby options with compatible charging, food and restrooms scheduled to be open at arrival. **Charge**, **Food**, and **Restroom** show their respective options. The list includes every matching stop ahead. Use **All areas** to jump to a part of the route.
- Each stop shows the extra driving time for leaving the corridor and rejoining it, excluding the time spent at the stop. Tap a stop for hours and access details, then tap **Navigate to stop**. When you reach it, tap **Resume drive** to follow the bundled re-entry route.
- Scroll the stops to frame the visible cards and your position on the map with a 250 ms camera transition. The colored dots match across the map and list. Panning or pinching the map shows the closest eligible stops in view. Scroll the list to frame its visible stops again. The blue **You** marker shows your GPS position. When you are off the bundled route, the stop list shows straight-line distances from your GPS position until route-based driving distances and ETAs are available. Drag the map to pan or pinch to zoom. Tap **Recenter** to follow the road ahead: your position stays in the bottom third of the map, and the zoom adjusts so the next stop stays in view, both kept clear of a 10% margin at the map edges. **Trip** has a **Dark mode** toggle, and light mode is the default.
- Tap **To Whistler** or **To Vancouver, WA** in the header to choose the trip direction. Each direction keeps its own stop navigation, progress, and border crossing.
- **Trip** switches between Peace Arch and Pacific Highway, adds an optional border delay to cross-border ETAs, and controls voice guidance and adapter filtering. Select a crossing before reaching the Blaine exits. Both bundled routes follow general passenger lanes.
- The northbound preview assumes Friday, December 11, 2026 at 4:30 p.m. Washington time at the border. During the drive, the app uses the current time, the GPS position, the offline route's speed profile, and up to the last hour of driving progress. B.C. stop times use UTC−7.
- Spoken turns use an English offline text-to-speech voice installed on the phone. The app always displays turns on-screen when a GPS fix is on the route.

The vehicle profile is a 2020 Chevrolet Bolt EV with CCS and an enabled GM/Tesla-approved NACS DC adapter setting. Set the adapter switch off if your adapter is AC-only or is not approved for DC use. Tesla-only locations are excluded. Charger activation and payment may require a card, provider app, or data connection.

## Data coverage

The data pack is dated December 10, 2026. The public charger records derive from the [U.S. Department of Energy Alternative Fuels Data Center](https://developer.nlr.gov/docs/transportation/alt-fuel-stations-v1/all/). The catalog lists stations recorded as in service and distinguishes scheduled access from live stall status. Stop details link to operators, including live stall counts on the Pilot travel-center pages. Venue hours and exceptions are subject to change. Sources for individual services are in [stop_services.json](scripts/stop_services.json).

The route, ramps, and background roads are © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright), available under the [Open Database License](https://opendatacommons.org/licenses/odbl/1-0/). Routing was computed by [OSRM](https://project-osrm.org/). The derived map and route data are available in `app/src/main/assets` with their generation scripts in `scripts`. Navigation covers both directions, with separate turn instructions, stop detours, and direction-specific rest areas. Beyond that corridor, the app displays the GPS position and asks the driver to return to the highlighted route.

## Build

Use JDK 17 and Android SDK 35.

```sh
./gradlew :app:assembleDebug
```

The APK is in `app/build/outputs/apk/debug/app-debug.apk`. Run the unit tests with `./gradlew :app:testDebugUnitTest`. GitHub Actions runs the tests and builds the APK for every pull request and push to `main`. Download the APK from the **RoadTrip-debug-apk** artifact on the workflow run. To regenerate trip or map data, run `python3 scripts/build_trip.py` or `python3 scripts/build_map.py` with network access. Regenerating against today's upstream data may change geometries, hours, and station records.

Enable **Sim mode** in **Trip** to drag the Sim marker on the route and tap the marker to set a speed from 0 to 85 mph, and hold and drag it to choose the direction of travel. Use **Simulation controls** to change speed or turn around. When a stop is selected with **Navigate to stop**, Sim mode asks whether to take its exit during the last 30 seconds before it. Tap **Take exit** to drive the exit route to the stop, then **Resume drive** to return to the route. Exit Sim to restore the prior trip and resume GPS. The simulated location advances while the app is in the foreground.

Whole Foods Westlake, 2210 Westlake Ave in Seattle, is a required waypoint on each trip. The app selects it automatically until you pass it. Tap **Skip stop** to drop it for that direction, or open it from the list and tap **Navigate to stop** to add it back. The EVgo chargers support CCS. Confirm multi-day parking separately with the parking operator before leaving the vehicle.
