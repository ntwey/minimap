# Architecture Blueprint — Pixel Watch 3 Standalone Minimap

This document outlines the technical architecture for a standalone, ultra-low-power **Wear OS 5** city exploration minimap targeting the **Pixel Watch 3**.

---

## 1. Target Hardware: Pixel Watch 3

Designing directly for the Pixel Watch 3 shapes several key architectural choices:

* **LTPO AMOLED Display (41 mm: `408×408` px / 45 mm: `456×456` px):** Pure black (`#000000`) pixels draw zero power, and the panel scales down to 1 Hz on static frames. Rendering unvisited fog as true black turns the fog-of-war aesthetic into a natural battery saver.
* **32 GB On-Device Storage:** Easily holds multiple offline city packs (a medium-to-large city at zoom levels `13–17` is typically ~30–100 MB).
* **Haptic Rotating Crown:** Provides smooth, one-handed zoom between street-level walking view and whole-city fog overview.
* **Standalone Multi-Constellation GNSS + Compass:** Works without a phone, and automatically borrows paired phone GPS via `FusedLocationProviderClient` when a phone is nearby to save watch battery.
* **Wear OS 5 (Android 14 / API 34+):** Enforces `foregroundServiceType="location"` and runtime notification permissions for background GPS tracking.

---

## 2. System Architecture

```mermaid
flowchart TD
    subgraph PC ["PC (One-Time City Prep)"]
        OSM["OSM Extract (.osm.pbf) / Local Tile Renderer"] --> MBT["city.mbtiles (Offline Dark Tiles)"]
        OVP["Overpass API Query"] --> POI["pois.json (Sightseeing '?' Spots)"]
    end

    MBT -- "adb push" --> FS["Watch App External Storage"]
    POI -- "adb push" --> FS

    subgraph Watch ["Pixel Watch 3 (Standalone Wear OS App)"]
        GPS["LocationTrackingService (Foreground + Ongoing Activity)"]
        SENS["Compass / Rotation Vector Sensor"]
        FOG["FogDiscoveryEngine + Room DB (Visited Cells & POIs)"]
        TILE["MBTilesReader (SQLite + LRU Bitmap Cache)"]
        UI["Compose Minimap Canvas (PorterDuff Fog Mask + Crown Zoom)"]
        HAPTIC["Vibrator (Discovery Buzz)"]

        FS --> TILE
        FS --> FOG
        GPS --> FOG
        FOG -- "New '?' within 35 m" --> HAPTIC
        FOG --> UI
        TILE --> UI
        SENS --> UI
    end
```

### Suggested Package Layout

```text
wear/src/main/java/com/ntwey/minimap/
├── data/
│   ├── tiles/
│   │   ├── MBTilesReader.kt        # Reads PNG/WebP blobs from SQLite .mbtiles + LruCache
│   │   └── MercatorMath.kt         # Lat/Lon <-> XYZ tile & pixel conversions
│   ├── db/
│   │   ├── AppDatabase.kt          # Room database
│   │   ├── VisitedCellEntity.kt    # Persistent fog-of-war grid cells
│   │   └── PoiEntity.kt            # Sightseeing '?' spots + discovered state
│   └── CityPackLoader.kt           # Loads pois.json & detects .mbtiles in app files dir
├── location/
│   ├── LocationTrackingService.kt  # Foreground service + Wear OngoingActivity
│   ├── FogDiscoveryEngine.kt       # Marks new cells, checks 35 m POI radius, triggers haptics
│   └── CompassManager.kt           # Sensor.TYPE_ROTATION_VECTOR (active only when interactive)
└── ui/
    ├── MinimapScreen.kt            # Compose Canvas renderer, crown zoom, tap controls
    ├── AmbientMinimapView.kt       # Ultra-low-power Always-On mode view
    └── DiscoveryBanner.kt          # Brief overlay when a '?' landmark is uncovered
```

---

## 3. Core Subsystems

### A. Offline Map Tiles (`.mbtiles`) Without Heavy Map SDKs

An `.mbtiles` archive is a standard SQLite database, so Android's built-in `SQLiteDatabase` reads it directly with **zero third-party map SDK overhead**:

* **Tile query:**
  ```sql
  SELECT tile_data FROM tiles
  WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?
  ```
* **XYZ-to-TMS Y-flip (critical):** Standard Web Mercator formulas yield `xyzY` (top-to-bottom), whereas the MBTiles specification stores `tile_row` in **TMS** order (bottom-to-top):
  ```kotlin
  val tmsY = (1 shl zoom) - 1 - xyzY
  ```
* **Recommended zoom levels:** `13` (city-wide fog progress), `15` (neighborhood), `16` (default walking minimap), `17` (dense alleys/plazas). Skipping `18+` reduces pack size by ~75%.
* **Memory budget:** Cache decoded `256×256` tile `Bitmap` objects in an `android.util.LruCache<TileKey, Bitmap>` capped around 12–16 MB. Only 4–9 tiles are visible on the circular watch viewport at any time.

### B. Fog-of-War Persistence

Rather than maintaining a fixed-size city bitmap, quantize GPS fixes into a **global ~10–15 m Web Mercator integer grid**:

```kotlin
@Entity(tableName = "visited_cells", primaryKeys = ["gx", "gy"])
data class VisitedCellEntity(
    val gx: Int,
    val gy: Int
)
```

* **Write deduplication:** Keep an in-memory `HashSet<Long>` (bit-packing `gx` and `gy` into a 64-bit `Long`) so Room only receives an insert when the user enters a **new** cell.
* **Fast viewport queries:** Fetch only cells visible on screen:
  ```sql
  SELECT gx, gy FROM visited_cells
  WHERE gx BETWEEN :minGx AND :maxGx
    AND gy BETWEEN :minGy AND :maxGy
  ```
* **Footprint:** Works anywhere on Earth with no bounding-box limit; walking 15 km adds ~1,500 rows (**< 40 KB**).

### C. Fog-of-War GPU Masking (Jetpack Compose `Canvas`)

Render each frame inside a circular clip in three layers:

1. **OLED Black Base:** Fill `#000000`.
2. **Offscreen Masked Map Layer (`CompositingStrategy.Offscreen`):**
   * Draw visible offline tiles around the current `(lat, lon)`.
   * Apply a mask pass with **`BlendMode.DstIn`**:
     * For every visited `(gx, gy)` in the viewport (plus current GPS position), draw a white radial-gradient circle (`radius ≈ 45 m` scaled to current zoom, feathered alpha from `1f` at center to `0f` at edge).
     * `BlendMode.DstIn` preserves the street map **only** inside visited clearings; unvisited pixels become transparent and drop to pure `#000000`.
3. **Unmasked HUD Layer (Always Visible Through the Fog):**
   * Subtle dark-gray distance ring (`#1E1E1E`) and cardinal `N` tick on the bezel edge.
   * **Undiscovered `?` markers** in high-contrast gold (`#E8B949`) so unexplored spots draw you forward.
   * **Edge chevrons:** Directional pointers along the circular rim pointing toward the 1–3 closest undiscovered `?` markers outside the current viewport.
   * **Discovered POIs:** Muted teal/silver landmark icons.
   * **Player Arrow:** Centered directional triangle rotated by `CompassManager`.

### D. Sightseeing `?` Discovery System

Each city ships with a lightweight `pois.json` imported into Room on first load:

```json
[
  {
    "id": "osm_node_12345",
    "name": "Brandenburg Gate",
    "category": "monument",
    "lat": 52.516275,
    "lon": 13.377704,
    "hint": "18th-century neoclassical monument"
  }
]
```

* **Proximity check:** On each GPS update, filter undiscovered POIs with a fast bounding box, then compute exact distance using `Location.distanceBetween(...)`.
* **Discovery trigger (`distance <= 35f` m):**
  1. Mark `discovered = true` and store `discoveredAt` in Room.
  2. Fire a double-pulse haptic via `VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 120), -1)`.
  3. Display a brief `DiscoveryBanner` (e.g., `"Discovered: Brandenburg Gate • 12 / 45"`).

---

## 4. Battery & Wear OS 5 Optimization Strategy

| Subsystem | Implementation | Why It Matters |
| :--- | :--- | :--- |
| **GPS Updates** | `FusedLocationProviderClient` (`PRIORITY_HIGH_ACCURACY`, `intervalMillis = 5000`, `minUpdateDistanceMeters = 8f`) | Avoids unnecessary wakeups while standing still; automatically leverages paired phone GPS when available. |
| **Ambient Mode** | `AmbientLifecycleObserver`: unregister compass on `onEnterAmbient`, render minimal `#000000` view (player dot + nearest `?` direction/distance) | Lets the Pixel Watch 3 LTPO display drop to 1 Hz with >95% black pixels. |
| **Compass Sensor** | `Sensor.TYPE_ROTATION_VECTOR` at `SENSOR_DELAY_UI`, active only while interactive | Prevents continuous IMU drain when your wrist is lowered. |
| **Ongoing Activity** | Bind `OngoingActivity` to the foreground service notification | Keeps GPS alive reliably in background and adds a 1-tap minimap chip on the watch face. |
| **Crown Input** | Attach `onRotaryScrollEvent` + `FocusRequester` (`requestFocus()` on launch) to the minimap composable | Enables native haptic crown zoom without two-finger gestures. |

---

## 5. Open Design Choices

Consider settling these early before Milestone 2:

1. **Map Orientation:**
   * **North-up** (only the player arrow rotates): sharpest street labels and lowest CPU/GPU cost.
   * **Heading-up** (entire map rotates with compass): closest to *The Witcher 3* minimap feel.
2. **POI Curation Density:**
   * Requiring OpenStreetMap `wikidata`/`wikipedia` tags keeps `?` markers focused on major landmarks.
   * Relaxing that filter includes smaller local gems (street art, benches/viewpoints, statues).
