# Minimap

A low-power, standalone **Wear OS** sightseeing minimap built for the **Pixel Watch 3**—inspired by *The Witcher 3*'s circular minimap.

Explore any city on foot with an offline street map hidden behind a persistent **fog of war**, guided by undiscovered **`?`** sightseeing markers that reveal landmarks as you reach them.

---

## Core Features

* **True-Black OLED Fog of War:** Unvisited parts of the city render as `#000000` (OLED pixels off) and clear smoothly as you walk through them.
* **Witcher-Style `?` Sightseeing Spots:** Curated offline points of interest (monuments, viewpoints, historic sites, museums, artwork) appear through the fog; walking within ~35 m triggers a haptic buzz and uncovers the landmark.
* **Standalone Offline Operation:** Map tiles (`.mbtiles`) and POIs (`pois.json`) live directly on the watch—no mobile data or phone tethering required.
* **Pixel Watch 3 Native Controls:** Haptic rotating crown zoom, Wear OS 5 Ongoing Activity watch-face chip, and 1 Hz LTPO Always-On Ambient Mode.

---

## Documentation

* **[Architecture Blueprint](docs/ARCHITECTURE.md)** — Hardware tradeoffs, system diagram, offline `.mbtiles` reader math, fog-of-war storage & GPU masking pipeline, and battery optimization strategy.
* **[Developer & Pixel Watch 3 Setup](docs/SETUP.md)** — Android Studio configuration, Wear OS 5 manifest/permissions, wireless ADB pairing & sideloading for Pixel Watch 3, and offline city-pack creation.

---

## Quick Start

1. **Generate a complete city pack (POIs + dark-OLED map tiles) in one command:**
   ```bash
   pip install pillow
   python3 tools/pack_city.py "Bern"
   # Optional: add --push to automatically send both files to your Pixel Watch 3!
   ```
2. **Build & install the Wear OS watch app (`:wear`) and optional Android phone companion (`:phone`):**
   ```bash
   ./gradlew assembleDebug
   adb install -r wear/build/outputs/apk/debug/wear-debug.apk
   # Optional: install the Android phone companion app to transfer city packs without ADB:
   adb install -r phone/build/outputs/apk/debug/phone-debug.apk
   ```
3. **Push your offline city pack to the watch** (or use `--push` in step 1):
   ```bash
   adb shell mkdir -p /sdcard/Android/data/com.ntwey.minimap/files/maps
   adb push city_packs/bern.mbtiles /sdcard/Android/data/com.ntwey.minimap/files/maps/
   adb push city_packs/bern_pois.json /sdcard/Android/data/com.ntwey.minimap/files/maps/
   ```
   *(Tip: Tap **SIM** at the bottom of the watch screen to test fog-of-war clearing and `?` discovery indoors!)*

---

## Build Roadmap

- [x] **Milestone 1 — Offline Tile Viewer + Crown Zoom:** Read local `city.mbtiles`, render tiles centered on position, and wire up Pixel Watch 3 rotating crown zoom.
- [x] **Milestone 2 — Live GPS + Fog of War:** Foreground `LocationTrackingService`, Room `VisitedCellEntity` persistence, and Compose `SrcIn`/`SrcAtop` circular fog reveal.
- [x] **Milestone 3 — `?` Sightseeing Discovery & Haptics:** Load `pois.json`, render `?` markers + rim chevrons through the fog, detect ~35 m proximity, show discovery banner, and trigger haptic feedback.
- [x] **Milestone 4 — Polish & Power Optimization:** Compass heading arrow + `N-UP`/`HDG` toggle, `AmbientLifecycleObserver` 1 Hz LTPO always-on view, and Wear OS `OngoingActivity` watch-face chip.
- [ ] **Next — Multi-City Switcher & Stats Screen:** In-app city selector, discovered landmark log, and `% explored` city progress summary.

---

## License

Licensed under the [Apache License 2.0](LICENSE).
