# Minimap

A low-power, standalone **Wear OS** sightseeing minimap built for the **Pixel Watch 3**—inspired by *The Witcher 3*'s circular minimap.

Explore any city on foot with an offline street map hidden behind a persistent **fog of war**, guided by undiscovered **`?`** sightseeing markers that reveal landmarks as you reach them.

---

## Core Features

* **True-Black OLED Fog of War:** Unvisited parts of the city render as `#000000` (OLED pixels off) and clear smoothly as you walk through them.
* **Witcher-Style `?` Sightseeing Spots & Landmark Codex:** Curated offline points of interest (multilingual OSM names, category icons, zoomed labels) appear through the fog; walking within ~35 m triggers a haptic buzz, records them in the Landmark Codex, and tracks exploration quests, daily mysteries, and bezel completion %.
* **On-Foot Street Routing, Turn Haptics & Witcher Senses Sonar:** Offline CSR walking-graph A* routing with turn-by-turn haptics (`↰`/`↱`/`↺`/`✓`), Scout drag-to-pan mode, and proximity sonar pulses within 150 m.
* **Standalone Wear OS App (`:wear`) + Android Phone Companion (`:phone`):** Stream offline city packs (`.mbtiles`, `_pois.json`, `_walk_graph.json`) and back up / restore exploration progress directly from your phone over Wear OS Data Layer — no ADB required.
* **Pixel Watch 3 Native Surfaces & Health:** Haptic rotating crown zoom, Wear OS Tile & Watch-Face Complication, Ongoing Activity chip, 1 Hz LTPO Always-On Ambient Mode, and opt-in Wear OS Health Services walking workouts.

---

## Documentation

* **[Architecture Blueprint](docs/ARCHITECTURE.md)** — Hardware tradeoffs, system diagram, offline `.mbtiles` reader math, fog-of-war storage & GPU masking pipeline, and battery optimization strategy.
* **[Developer & Pixel Watch 3 Setup](docs/SETUP.md)** — Android Studio configuration, Wear OS 5 manifest/permissions, wireless ADB pairing & sideloading for Pixel Watch 3, and offline city-pack creation.

---

## Quick Start

1. **Generate a complete city pack (POIs + dark-OLED map tiles + walk graph) in one command:**
   ```bash
   pip install pillow
   python3 tools/pack_city.py "Bern"
   # Optional: add --push to automatically send the pack to your Pixel Watch 3!
   ```
2. **Build & install the Wear OS watch app (`:wear`) and optional Android phone companion (`:phone`):**
   ```bash
   ./gradlew assembleDebug
   adb install -r wear/build/outputs/apk/debug/wear-debug.apk
   # Optional: install the Android phone companion app to transfer city packs without ADB:
   adb install -r phone/build/outputs/apk/debug/phone-debug.apk
   ```
3. **Transfer your offline city pack to the watch** via the `:phone` companion app (or `adb push`):
   ```bash
   adb shell mkdir -p /sdcard/Android/data/com.ntwey.minimap/files/maps
   adb push city_packs/bern.mbtiles /sdcard/Android/data/com.ntwey.minimap/files/maps/
   adb push city_packs/bern_pois.json /sdcard/Android/data/com.ntwey.minimap/files/maps/
   ```
   *(Tip: Tap **SIM** at the bottom of the watch screen to test fog-of-war clearing and `?` discovery indoors!)*

---

## Build Roadmap

- [x] **Milestone 1 — Offline Tile Viewer + Crown Zoom:** Read local `city.mbtiles`, render tiles centered on position, and wire up Pixel Watch 3 rotating crown zoom.
- [x] **Milestone 2 — Live GPS + Fog of War:** Adaptive foreground `LocationTrackingService`, Room `VisitedCellEntity` persistence, and Compose `SrcIn`/`SrcAtop` circular fog reveal.
- [x] **Milestone 3 — `?` Sightseeing Discovery, Routing & Haptics:** Offline POIs, street A* routing, turn-by-turn haptics, Witcher Senses sonar, and Scout drag-to-pan mode.
- [x] **Milestone 4 — Codex, Quests, Surfaces & Localization:** Landmark Codex, city completion bezel arc, Daily Mystery `?`, Wear OS Tile & Complication, Settings & City Switcher, and EN/DE/FR UI + multilingual OSM landmark names.
- [x] **Milestone 5 — Phone Companion & Health Services:** `:phone` companion app for Wear OS Data Layer city-pack streaming and backup/restore, plus opt-in Wear OS Health Services `ExerciseClient` walking workouts.

---

## License

Licensed under the [Apache License 2.0](LICENSE).
