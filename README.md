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

## Build Roadmap

- [ ] **Milestone 1 — Offline Tile Viewer + Crown Zoom:** Read local `city.mbtiles`, render tiles centered on a test coordinate, and wire up Pixel Watch 3 rotating crown zoom.
- [ ] **Milestone 2 — Live GPS + Fog of War:** Add foreground `LocationTrackingService`, Room `VisitedCellEntity` persistence, and Compose `BlendMode.DstIn` circular fog reveal.
- [ ] **Milestone 3 — `?` Sightseeing Discovery & Haptics:** Load `pois.json`, render `?` markers + rim chevrons through the fog, detect ~35 m proximity, show discovery banner, and trigger haptic feedback.
- [ ] **Milestone 4 — Polish & Power Optimization:** Add compass heading arrow, `AmbientLifecycleObserver` always-on screen, `OngoingActivity` chip, and city exploration stats (`% explored`, `X / Y discovered`).

---

## License

Licensed under the [Apache License 2.0](LICENSE).
