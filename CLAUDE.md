# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```sh
# Build (creates executable JAR in top directory)
./mvnw clean package            # Linux/Mac
mvnw.cmd clean package          # Windows

# Run tests
./mvnw -B verify                # Full test suite (same as CI)
./mvnw test -Dtest=ChargingQueueWaitingScoringHandlerTest   # Single test class

# Run the BET scenario
java -jar matsim-example-project-0.0.1-SNAPSHOT.jar [path/to/config.xml]
# RunBetScenario.main() defaults to scenarios/BETs/tests/10_BETs_Test/config.xml
```

Java 17 required. Maven wrapper is bundled, no system Maven needed. On Windows, JAVA_HOME must point to a JDK 17+.

**Known:** `RunMatsimTest` fails because the equil test scenario lacks a `chargersFile` in the EV config. This is a pre-existing config issue, not a code bug.

## Architecture

This is **MATSim-MPM**: a MATSim extension for simulating **Battery Electric Trucks (BETs)** on German highway networks with physics-based energy consumption, charging-aware routing, mandatory driving-time regulation stops, charger queuing, and rest area infrastructure. Built on MATSim 2024.0 and its EV contrib.

### Module Hierarchy (Guice DI)

`RunBetScenario` (entry point) installs:

1. **`MpmEvModule`** → `MpmEvBaseModule` → installs:
   - `ElectricFleetModule` — electric vehicle fleet from XML
   - `ChargingInfrastructureModule` — charger locations/specs
   - `ChargingModule` — charging logic
   - `MpmDischargingModule` — custom energy consumption (see below)
   - `MpmEvStatsModule` — SOC profiles, charger occupancy stats
   - `VehicleChargingHandler` — QSim event handler for charging interactions

2. **`MpmEvNetworkRoutingProvider`** — replaces default car routing with EV-aware multi-stop routing

3. Custom bindings: `ChargingWaitingScoringFunctionFactory` (scoring), charger-type-specific `ChargingLogic` factories (`HoldUntilLeaveChargingLogic` for normal chargers, `RejectIfFullChargingLogic` for `DC_slow` rest-area chargers)

### Key Packages (`org.matsim.mpm`)

- **`discharging/`** — Energy consumption models implementing `DriveEnergyConsumption`:
  - `MpmDynamicBetDriveEnergyConsumption` — full physics model (rolling resistance, aerodynamic drag, grade from z-coords, recuperation, mass=12t default). Precomputes power lookup tables.
  - `BetDriveEnergyConsumption` — simple fixed-rate model (1200 Wh/km)
  - `CalibrationParams` — loads `.properties` files for Optuna parameter optimization
  - `TripPayload` / `TripTracker` — optional per-trip payload: activity attribute `payload` [kg] on the trip's origin activity (not the leg, MATSim drops leg attributes on rerouting; the router gets it as trip attributes). The tracker (event handler) records per vehicle from which time which payload applies and when it leaves traffic; the QSim consumption and `PowerLimitedLinkSpeedCalculator` look it up by link enter/exit time. Without the attribute, the vehicle type's `payload` applies.
  - Stop-and-go: before every stop (leaving traffic: activity, charging/rest stop) the model brakes to 0 on the last link and recuperates (`stopsAtEnd`, `StopAwareDriveEnergyConsumption`); after a time gap between links it starts from standstill. The router passes `stopsAtEnd` for the last link of every (sub-)leg.
  - `MpmDriveDischargingHandler` — replaces the EV contrib's `DriveDischargingHandler`: the contrib buffers VehicleLeavesTraffic until the next step and then removes the vehicle's *current* drive, so a vehicle that departs again within a second lost its whole next trip (nondeterministically). Ours keeps a reference to the drive each event belongs to.

- **`routing/`** — EV-aware routing with charging stop insertion. `MpmEvNetworkRoutingModule` is the central class and implements iterative sub-leg routing:
  1. **`calcRoute()`**: Two-pass penalty system (penalize congested chargers), then a loop that repeatedly calls `computeStops()` on the remaining route, takes the first stop, routes to it, updates state (energy, driving time, rest flag), and continues.
  2. **`computeStops()`**: Timing-first loop over driving segments, each up to the next mandatory stop of the `DriveClock`: a 45-min break after 4.5 h driving since the last break, an 11-h rest after 9 h daily driving (`MAX_OVERALL_DRIVE_TIME_PER_DAY`), whichever comes first. If the daily limit falls at most `REST_INSTEAD_OF_BREAK_WINDOW` (30 min driving) after the due break, the rest is taken at the break's position instead (`DriveClock.restIsNext()`), avoiding a 45-min break followed shortly by the 11-h rest; the window is shorter than the break, so arrival is never later. Each segment produces that timing/rest stop and energy stops when SoC would drop below 20%. Stop types: `"Energy"`, `"Timing"` (45-min break), `"Rest"` (11-h overnight).
  - Key constants: `MAX_DRIVE_TIME_WITHOUT_BREAK=4.5h`, `MIN_SOC=0.2`, `MAX_FAST_SOC=0.9`, `CHARGER_SEARCH_BUFFER=10min`, `REST_AREA_GRACE=15min`, `PLANNING_CHARGER_POWER=720kW`.
  - SoC carries over between trips: the router stores the planned arrival SoC as leg attribute `plannedArrivalSoc` on the last leg of each trip; the next trip starts planning from the nearest such leg before it in plan order (found via a temporary marker on the origin activity; not by time, because late arrivals make departures precede computed arrivals), else `initialSoc`.
  - Link travel times for stop planning, driving-time clocks, arrival times and consumption estimates use the QSim speed model (`PowerLimitedLinkSpeedCalculator.drivingSpeed`: vehicle max speed, power limit on grades with the trip payload, `speedFactor`; `CalibrationParams` is bound by `MpmDischargingModule`). Path choice still uses the provider's `VehicleSpeedTravelTime`.
  - Charging durations use the bound `ChargingPower` (EV contrib default `min(plug_power, 1C)`), also for the `PLANNING_CHARGER` in `computeStops()`.
  - Driving time carries over between trips like SoC: the last leg of each trip also gets `plannedArrivalTime`, `drivingTimeSinceBreak` and `drivingTimeToday`. A trip departs at its activity end time, but not before the previous trip's planned arrival (late trucks leave at once in the QSim, so delays from inserted rests carry over); an activity with only `max_dur` (e.g. a transshipment stop) ends that duration after the planned arrival (`plannedDeparture`, like the QSim's `tryEndTimeThenDuration`; the PlanRouter's departure time ignores inserted stops). The planned stay at the activity in between (that departure − planned arrival) counts as daily rest if ≥ 9 h (both clocks 0) and as a break if ≥ 45 min (time since break 0, daily driving time continues); shorter stays (loading/unloading is "other work" under EU 561/2006) do not interrupt the clock. An origin activity with attribute `otherWork=true` (`OTHER_WORK_ATTR`, e.g. a long transshipment) never counts as break or rest, whatever its length (`stayAtActivity`).
  - Depot chargers: vehicles with `initialSoc` = 1.0 only charge at timing/rest stops if they can't reach the destination with MIN_SOC; otherwise they just rest without occupying a charger. This is a vehicle property, independent of the SoC carried over from the previous trip.
  - `mpmRouting.charging=false`: no energy stops and no charging at breaks (they rest on the route or at a rest area). For distance/driving-time/consumption studies; give the vehicles a large battery so they never run empty in the QSim.
  - `MpmEvNetworkRoutingProvider` — factory/provider for the routing module
  - `RestAreaSpecification`, `RestAreaReader` — highway Rastplätze loaded from XML via `MpmRoutingConfigGroup` (`restAreasFile` param), used for non-charging rest stops via `StraightLineKnnFinder`

- **`charging/`** — `MpmVehicleChargingHandler` (deterministic charger selection using activity type encoding, e.g. `"car DC_fast charging interaction"` vs `"car DC_slow charging interaction"`), `HoldUntilLeaveChargingLogic` (queue-based), `RejectIfFullChargingLogic` (no queuing for rest area chargers)

- **`scoring/`** — `ChargingQueueWaitingScoringHandler` tracks per-agent waiting time in charger queues via event pairs (`QueuedAtChargerEvent` → `ChargingStartEvent`) and applies a score penalty using the `waiting` utils/hour parameter.

- **`stats/`** — `ChargerQueuingCollector` (queue times via events), `ChargerWaitingTimeTracker` (feeds congestion data back to routing penalties), `MpmChargingProceduresCSVWriter` (per-stop CSV with stop type classification), `RouteDetourTracker`

- **`run/`** — Entry points `RunBetScenario` (accepts optional config path as arg) and `RunSectionScenario`; `archive/` has legacy runners

### Scenario Structure

Scenarios live under `scenarios/` with MATSim XML configs referencing:
- Network file (with z-coordinates for elevation)
- Plans file (agent activity chains)
- Vehicle definitions (battery capacity, initial SOC)
- Charger infrastructure XML (locations, power ratings)
- Coordinate system: EPSG:4839 (German)

Config uses custom MATSim modules: `ev`, `mpmRouting`. Test scenarios: `scenarios/BETs/tests/` (default: `10_BETs_Test`). Production variants by penetration rate (1–20%), charger network (operational/deutschlandnetz), and diesel reference. VECTO calibration scenarios: `scenarios/VECTO_*`.

### Conventions

- Package root: `org.matsim.mpm`
- Event-driven architecture with MATSim event handlers
- Charging activity types encode charger type in the string (parsed by handler)
- Stop reasons stored as strings in `StopPlan.reason` field

### Testing

JUnit 5 with MATSim's `MatsimTestUtils`. `RunMatsimTest` runs the equil example scenario through `RunBetScenario` and compares output plans and events against `test/input/` (currently failing, see above). Unit tests: `ChargingQueueWaitingScoringHandlerTest`, `LoadDependentRollingResistanceTest`.

## Python Network Generation Pipeline

Scripts run **in sequence** (numbered 01–05); `run_04_parallel.py` parallelises step 04. Dependencies: `python/network-generation/requirements.txt`. Further scripts in the same folder: section extraction (`extract_representative_sections*.py`, `repair_section_chains.py`), link-length variants and section energy analysis (`generate_section_link_length_variants.py`, `run_section_energy_analysis.py`), elevation evaluation (`evaluate_elevation_resolution.py`, `matsim_grade_eval.py`), real-trip validation and plotting (`realtrip_*.py`, `plot_*.py`). All outputs go to `python/network-generation/data/`.

| Script | Input | Output | Purpose |
|--------|-------|--------|---------|
| `01_save_filtered_osm_locally.py` | **Geofabrik-PBF** (`--source pbf`, Default; Download + lokales Filtern via pyosmium) oder Overpass (`--source overpass`, nur kleine Gebiete) | `germany_simplified_DF.gpkg`, `germany_detailed_sorted_DF.gpkg`, `germany-latest.osm.pbf(.source.txt)` | Download + sort OSM edges; match simplified to detailed segments |
| `02_generate_3d_roads_from_osm.py.py` | `.gpkg` files | 3D road geometry | **DEPRECATED (2026-06)** – Höhen kommen jetzt direkt aus dem DTM in 04 |
| `03_build_kdtree_from_filtered_points.py` | DTM `.tif` files (in `data/`) | `*.npz` | **DEPRECATED (2026-06)** – KD-Tree arbeitete im Grad-Raum (anisotrop) + float32; ersetzt durch direktes DTM-Sampling in 04 |
| `04_build_matsim_network_from_local_osm_and_kdtree.py` | `.gpkg` + **DTM `.tif`** | `Germany_max_*_long_V0.xml.gz` | Build MATSim XML network with 3D nodes; splits long links. Höhen via direktem bilinearem DTM-Sampling (`load_dtm`/`sample_heights`), kein npz mehr |
| `05_smooth_matsim_network.py` | `xml.gz` network | smoothed `xml.gz` network | **OPTIONAL/LEGACY (2026-06)** – Glättung + Brücken/Tunnel-Linearisierung sind jetzt in 04 integriert (auflösungsunabhängig). 05 nur noch für Netze ohne Kantengeometrie oder als Sensitivität; nach 04 NICHT nötig (sonst Doppelglättung) |

**DTM source data** (not in git, stored in `data/`):
- `DTM Germany 20m v3b by Sonny.tif` – primary elevation source
- `DTM Germany 50m v3b by Sonny.tif` – fallback

**Germany network:** `data/germany_network_200m_V8_osm20260101_clean.xml.gz` (max. link length 200 m, OSM data as of 2026-01-01; tracked, the only current network). Build commands, known limitations and changes vs. V4 in `data/README.md`. Only use the `_clean` network: `clean_network.py` adds turnaround links where carriageways end (national border, road ends) and keeps the largest strongly connected component; MATSim routing aborts on the raw output of script 04. A variant with measured truck speeds, `data/germany_network_200m_V8_osm20260101_clean_lkw_tempi.xml.gz` (written by `apply_truck_speeds.py`: `freespeed` = speed while rolling, link attribute `speedFactor` = travel speed / rolling speed), is used by `scenarios/BETs/germany_1pct_hola`; regenerate it whenever the base network changes. The BET scenarios and the paper section networks do NOT use it yet.

**Script 01 key logic:** Reads the detailed OSM graph once, cuts it at the national border, simplifies it with osmnx (`track_merged=True`) and assigns the detailed segments exactly via `merged_edges` (`--sort-impl merged`, default since 2026-12; `fast`/`legacy` are the old coordinate/OSMID heuristics that lost segments, only for reproducing old networks). **Border cut** (`cut_graph_at_border`, `--border-relation`, default 51477 = Germany, 0 = off): the network ends exactly on the border polygon read from the same PBF, using an existing OSM node within 0.5 m or inserting a new one; border nodes are listed in `<out-prefix>_simplified_DF_border_nodes.csv`. **Since 2026-10 the default source is a Geofabrik PBF extract** (`download_geofabrik` → `filter_pbf_to_osm` on the `highway` classes of `DEFAULT_HIGHWAY_FILTER` → `ox.graph_from_xml`), because overpass-api.de blocks automated bulk downloads (184 tiles for Germany). Provenance (URL, server Last-Modified, MD5) is written to `<pbf>.source.txt`. Without border cut the region boundary is the extract's clipping (a few km beyond the border); `--area` only names the outputs. The default `--out-prefix data/germany` overwrites existing GPKGs. Overpass path kept for small areas (`--source overpass`).

**Script 04 key logic:** Enforces `max_allowed_link_length` by recursively splitting long simplified edges at detailed segment boundaries. Elevation is assigned via **direct bilinear DTM sampling** (`load_dtm`/`sample_heights`, CRS-correct EPSG:4326→DTM-CRS, thread-safe, block + tiled paths) — replaces the old anisotropic degree-space KDTree/npz lookup. By default heights use **`assign_heights_along_corridors`**: per corridor the DTM is sampled densely (~`sample_step_m`) along the road geometry, the profile is gently smoothed once (`smooth_rms_m`, resolution-independent), **bridge/tunnel spans are linearised** between the at-grade ends (OSM `bridge`/`tunnel`, avoids bare-earth valley/mountain artifacts), and node z is read at each arc-length position. Both directions of a two-way road count as ONE edge when corridors are built (otherwise every through node would be a junction with raw DTM height). **Junction heights** (`blend_junctions`, default) are the length-weighted mean of all adjoining smoothed profiles, which are blended to that height over 100 m; junctions on bridges/in tunnels (`deck_junctions`, default) are interpolated along the structure between abutments/portals. This folds Script 05's smoothing into 04. Only OSM (`.gpkg`, topology) + DTM (`.tif`, elevation) are needed.

**Script 05 key logic:** Spline-smooths elevation along each network path using `scipy`. Config at top of file (INPUT_FILE, OUTPUT_FILE, SMOOTH_METHOD, MERGE_LINKS, etc.).

## Dependencies

- **Java:** MATSim 2024.0 with contribs: `ev`, `freight`, `application`, `simwrapper`, `vsp`
- **Python (network generation):** `osmnx`, `geopandas`, `scipy`, `numpy`, `pandas`, `shapely`, `tqdm`, `networkx`, `rasterio`
