# SHELMET Navigation

SHELMET Navigation integrates place search, driving route preview and turn-by-turn guidance into Live Data. Start Ride records telemetry with or without a destination. End Navigation clears guidance while ride recording continues.

## Architecture

```mermaid
flowchart LR
    UI[Compose Live Data] -->|search| P[Photon geocoding]
    UI -->|bind, plan, start and end| S[LocationService]
    GPS[Phone fused location] --> S
    S -->|one location stream| N[NavigationSession]
    N -->|route and alternatives| O[OSRM routing]
    N --> M[RouteProgressTracker]
    M --> N
    N --> V[AnnouncementScheduler and Pi Bluetooth voice client]
    V -->|prompt text| PIV[Pi voice receiver and speaker]
    N -->|StateFlow| UI
    UI --> L[MapLibre and OpenFreeMap]
    S -->|ride telemetry| H[Existing helmet Bluetooth SPP]
    S --> F[Foreground ride notification]
    S -->|recorded ride route matching| O
    UI -->|save and read rides| R[Room]
    UI -->|recent destinations| D[Local preferences]
```

Press and hold the map while stopped to use an exact pin. Phone location is shared across the map marker, route progress and ride recorder. The recorder retains its tighter GPS accuracy filter and existing distance calculation. Room stores the raw trace, available road match and speed samples when the rider saves the ride.

## Configure providers

Use HTTPS endpoints that implement the Photon API and OSRM HTTP API. Configure each at build time in local Gradle properties or in the CI build command.

```properties
shelmet.photonUrl=https://search.example.org
shelmet.osrmUrl=https://routes.example.org
```

```shell
./gradlew :app:assembleDebug -Pshelmet.photonUrl=https://search.example.org -Pshelmet.osrmUrl=https://routes.example.org
```

Use your own managed infrastructure or a gateway under your control. Import and update OSM coverage for the regions you serve. Configure the OSRM driving profile and support `/route/v1/driving` with step geometry and `/match/v1/driving`. The app uses Photon `/api/` and includes an adapter for `/reverse/`. Restrict backend access and apply quotas at the gateway. Keep credentials server-side and use public, credential-free HTTPS base URLs in the Android build.

Debug builds without overrides use the Photon and OSRM community demos for occasional evaluation. The Photon demo uses explicit search submission. A configured endpoint enables debounced autocomplete. Blank release endpoints disable provider-backed features. Historical ride recording still saves the raw GPS trace. The public OSRM demo is used for destination routes only, so debug rides do not upload full route traces to the demo. Public demos have no availability, traffic load or latency guarantees. [Photon demo conditions](https://github.com/komoot/photon#demo-server) · [OSRM API and policy](https://github.com/Project-OSRM/osrm-backend#request-against-the-demo-server)

## Provider evaluation

OSM data quality varies by region and feature. Verify building entrances, local address formats, PIN codes and landmarks with an India-specific corpus before release. The table describes documented capabilities. Regional coverage and latency rankings require measurements.

| Search provider | Coverage and query behaviour | Hosting, terms and fit |
|---|---|---|
| [Photon](https://github.com/komoot/photon) | OSM names, addresses and POIs, multilingual search, typo tolerance and location bias. Indian address detail follows the OSM import. | Apache-2.0 server. Self-host for continuous autocomplete, set your own rate limits, and attribute OSM. |
| [Pelias](https://pelias.io/) | Autocomplete and reverse geocoding. Multiple open data sources can supplement OSM addresses and localities, depending on regional imports. | Self-hosted or managed. Track each source's license and attribution. Adds import and search-cluster operations. |
| [Geoapify](https://www.geoapify.com/address-autocomplete/) | Hosted address/place autocomplete with proximity bias. Validate local POI and address coverage with real queries. | Token, credits and plan terms. Check quotas, attribution and caching terms. |
| [Google Places](https://developers.google.com/maps/documentation/places/web-service/policies) | Hosted autocomplete with place details, session tokens and proximity controls. | Billing and cache/display restrictions apply. Google Places imposes requirements on displaying Places content on a map. |
| [Mapbox Search Box](https://docs.mapbox.com/api/search/search-box/) | Hosted suggestions and retrieval with proximity bias. Check covered countries for the selected endpoint. | Token and session billing, display and storage restrictions. Confirm terms for MapLibre and OSM before using. |

| Routing provider | Guidance and profiles | Hosting and fit |
|---|---|---|
| [OSRM](https://github.com/Project-OSRM/osrm-backend/blob/master/docs/http.md) | Road geometry, alternatives, maneuvers, durations and map matching. The configured driving profile is car routing. | Self-hosted OSM routing fits the current stack. The demo is appropriate for occasional tests. |
| [Valhalla](https://valhalla.github.io/valhalla/) | Turn-by-turn directions, map matching and motorcycle costing. | Self-hosted. Consider after testing profile and regional restrictions. It requires a separate response adapter and graph pipeline. |
| [GraphHopper](https://docs.graphhopper.com/openapi/routing) | Route geometry, instructions, map matching and vehicle profiles. Confirm motorcycle availability for the chosen deployment. | Open routing engine and hosted credit-based API. Confirm plan/profile availability and attribution. |
| Commercial navigation services | Depending on service and region, may provide traffic, managed guidance, lane detail or motorcycle profiles. | Evaluate MapLibre display rights, data retention, fees, SDK constraints and published SLAs before selection. |

## Session and voice

```text
Idle → Waiting for GPS → Calculating → Preview → Guiding → Arrived
                           ↘ Route error         ↔ Locating / Checking position
                                                  → Recalculating → Guiding
                                                                  ↘ Retry backoff
```

Selecting a destination enables planning. The Start Ride button accepts a preview only with a recent accurate fix near its start. During a ride, direction depends on sequential projection onto the downloaded road geometry. A heading-aware search window limits jumps at crossings. Off-route confidence accumulates across moving fixes before recalculation. Failed requests back off from 15 to 120 seconds. Arrival requires two accurate fixes near the route end with matching along-route progress. End Navigation returns to Idle. Saving or discarding a ride ends its session. A started foreground service owns guidance during backgrounding and activity recreation. Process death ends the in-memory session.

The formatter uses provider maneuvers and road names. Speech thresholds scale with movement speed and maneuver type. Each stage is queued once per maneuver. The app sends prompt text to the bonded Raspberry Pi over a dedicated Bluetooth profile. The Pi uses eSpeak NG and its local speaker. Setup and pairing are described in the [Pi voice receiver guide](../raspberry-pi/voice/README.md). The existing GPS and contact-sync connection stays separate. Navigation prompts expire before transmission if the link remains unavailable. The Pi interrupts speech on mute, navigation end or link loss. The existing helmet firmware initiates SOS locally.

## Data and attribution

The public Photon demo receives submitted search terms. A configured Photon instance also receives an approximate coordinate rounded to two decimal places for proximity ranking. OSRM receives route endpoints, a movement bearing when available and sampled ride coordinates for road matching. OpenFreeMap receives normal map resource requests. HTTPS protects transport to each endpoint. The paired Pi receives the spoken instruction text over its authenticated Bluetooth link. Recent places are local, excluded from Android backup and removable from the search screen. The app includes no provider keys. Treat query strings as sensitive in gateway logs, and retain required OpenStreetMap and OpenFreeMap attribution.

The downloaded route supports local guidance during network loss. New search and rerouting require a connection. Offline map downloads, dynamic traffic, lane-level guidance and process-death recovery are outside this implementation.

## Emulator evidence

The emulator rendered actual Photon results for the query **Bengaluru Palace**. Selecting **Bangalore Palace** showed its street address and map pin. With a simulated Bengaluru GPS fix, OSRM returned a 3.7 km driving route at an estimated 10 minutes, plus an alternative. Moving the fix onto the provider's snapped public road produced a real instruction to turn right onto Doctor B R Ambedkar Veedhi in 470 m. The production app obtains position from the phone's fused location provider. The location input for this run came from the emulator.

- [Idle map](navigation-idle.png)
- [Expanded search and keyboard](navigation-search.png)
- [Live Photon results](navigation-suggestions.png)
- [Selected destination while waiting for permission](navigation-destination.png)
- [Live OSRM route preview and alternative](navigation-route-preview.png)
- [Active guidance using the live OSRM route](navigation-active.png)

The following screenshots use deterministic test routes and injected fixes. The basemap still uses MapLibre.

- [Fixture preview](navigation-fixture-preview.png) and [fixture guidance](navigation-fixture-active.png)
- [Next turn after backgrounding](navigation-fixture-next-turn.png)
- [Recalculation after a wrong turn](navigation-fixture-recalculating.png)
- [Arrival and ride choices](navigation-fixture-arrival.png)
- [Free-ride controls after ending guidance](navigation-fixture-free-ride.png)
- [Provider error and retry action](navigation-fixture-error.png)

The API 37 virtual device's default graphics path crashed in the existing MapLibre renderer. Testing used an app-specific ANGLE override. A single ADB-measured cold activity launch on that emulator took 1,258 ms. This was a smoke measurement with no device hardware baseline or renderer frame-time guarantee.

## Build and test results

- Debug and release APK assembly passed. All 12 JVM tests and all seven Android instrumented tests passed.
- JVM coverage includes coordinate validation, elapsed-time GPS freshness, sequential maneuvers, stationary jitter, confidence before rerouting, bounded retries, arrival and speech-stage deduplication.
- The Android suite checks Photon and OSRM response parsing plus real-screen journeys for route preview, start, voice controls, background and resume, recalculation, arrival, continued ride recording, saving to Room, free ride and error recovery.
- To reproduce, run `./gradlew :app:assembleDebug :app:assembleRelease :app:testDebugUnitTest`. Run `:app:connectedDebugAndroidTest` with the emulator connected. If the Android CLI layout server is active on the same emulator, release it before starting the accessibility-based journeys.
- The workspace did not expose Git metadata. The file inventory comes from the files edited and generated for the mission.

## Release assessment

The debug and release APKs assembled successfully. The current implementation is suitable for development and a controlled emulator pilot. Deploy and validate the HTTPS providers before distributing a release. OSRM estimates driving routes with its configured car profile. Reverse geocoding is available in the provider adapter. The pin workflow displays and preserves exact coordinates.

Observed results cover a single API 37 phone configuration. Local route progress uses downloaded geometry, but the live airplane-mode check only confirmed that ride telemetry persisted. The guidance card was absent at the end of that run, so live offline guidance continuity remains unverified. Notification permission can affect notification visibility while tracking still uses the location service. Independently verify audible speech, lock-screen operation, Bluetooth audio and helmet safety operations on physical hardware. No emergency SMS was sent during emulator testing.

## Change inventory

| Area | Files |
|---|---|
| Added navigation subsystem | `navigation/NavigationModels.kt`, `navigation/NavigationProviders.kt`, `navigation/RouteProgressTracker.kt`, `navigation/NavigationSession.kt`, `navigation/VoiceGuidance.kt`, `navigation/DestinationSearch.kt`, `navigation/NavigationMap.kt` |
| Updated app integration | `MainActivity.kt`, `LocationService.kt`, `TelemetryScreen.kt` |
| Updated configuration | `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml` |
| Added tests | `app/src/test/java/com/example/smarthelmet/navigation/NavigationTest.kt`, `app/src/androidTest/java/com/example/smarthelmet/navigation/ProviderParsingTest.kt`, `app/src/androidTest/java/com/example/smarthelmet/navigation/NavigationJourneyTest.kt` |
| Added documentation and screenshots | `docs/navigation.md`, `docs/navigation-*.png` |

## Physical-device release checklist

- Validate real addresses, entrances, hospitals, landmarks and PIN codes in intended service areas.
- Verify location reacquisition, parallel roads, overpasses, tunnels, U-turns, roundabouts and close maneuvers.
- Check the Pi speaker, Bluetooth reconnection, mute, locked-screen speech and notification access.
- Confirm ride distance and speed logging, saving and playback with and without a destination.
- Validate SPP speed and location telemetry and the helmet's existing SOS workflow in a controlled hardware setup.
- Load-test the deployment, audit provider terms, measure first-fix, search and route latency, and profile battery and map frame time on target phones.
