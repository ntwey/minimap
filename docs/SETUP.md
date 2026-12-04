# Developer & Pixel Watch 3 Setup Guide

Step-by-step instructions to configure Android Studio, connect your **Pixel Watch 3** over Wireless ADB, and build offline city packs (`.mbtiles` + `pois.json`).

---

## 1. Prerequisites

* **Android Studio** (latest stable release)
* **Android SDK Platforms:** Android 14 (API 34) and/or Android 15 (API 35)
* **Wear OS 5 Round Emulator** (recommended for testing walking routes indoors via GPX playback)
* **Android Platform Tools (`adb`)** on your `PATH`
* **Pixel Watch 3** and development machine on the **same Wi-Fi network**

---

## 2. Android Studio Project Configuration

1. Create a new project: **Wear OS → Empty Wear App** (Kotlin DSL).
2. Set `minSdk = 34`, `compileSdk = 35`, `targetSdk = 34` (or `35`).
3. Add core dependencies in `wear/build.gradle.kts`:

```kotlin
dependencies {
    // Wear OS Jetpack Compose
    implementation("androidx.wear.compose:compose-material:1.4.0")
    implementation("androidx.wear.compose:compose-foundation:1.4.0")
    implementation("androidx.wear:wear:1.3.0")                  // AmbientLifecycleObserver
    implementation("androidx.wear:wear-ongoing:1.0.0")          // Watch-face Ongoing Activity chip

    // Location & Local Persistence
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
}
```

4. Declare standalone watch metadata, Wear OS 5 location permissions, and the foreground service in `wear/src/main/AndroidManifest.xml`:

```xml
<uses-feature android:name="android.hardware.type.watch" />

<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.VIBRATE" />

<application ...>
    <meta-data
        android:name="com.google.android.wearable.standalone"
        android:value="true" />

    <service
        android:name=".location.LocationTrackingService"
        android:exported="false"
        android:foregroundServiceType="location" />
</application>
```

---

## 3. Connecting & Sideloading to Pixel Watch 3 (Wireless ADB)

Because the Pixel Watch 3 pogo-pin charger carries power only (no USB data), deployments and map transfers use **Wireless Debugging**.

1. **Enable Developer Options on the watch:**
   * Open **Settings → System → About → Versions**.
   * Tap **Build number** 7 times until Developer Options unlocks.
2. **Enable Wireless Debugging:**
   * Open **Settings → Developer options**.
   * Turn on **ADB debugging** and **Wireless debugging** (ensure Wi-Fi is connected).
3. **Pair your computer (one-time):**
   * Tap **Wireless debugging → Pair new device** on the watch.
   * Run on your PC using the pairing IP, port, and 6-digit code shown on the watch:
     ```bash
     adb pair <WATCH_IP>:<PAIR_PORT>
     ```
4. **Connect ADB:**
   * Use the main IP and port shown on the **Wireless debugging** screen (note: this port differs from the pairing port):
     ```bash
     adb connect <WATCH_IP>:<CONNECT_PORT>
     adb devices
     ```
   * Your Pixel Watch 3 now appears as a deployment target in Android Studio.

---

## 4. Generating Offline City Packs

Each city needs two files: `<city>.mbtiles` (offline dark-OLED map tiles) and `<city>_pois.json` (curated `?` sightseeing spots).

### Fastest Way: One-Command City Pack (`tools/pack_city.py`)

Enter just a city name to fetch both sightseeing POIs and dark-OLED tiles for the exact same area:

```bash
pip install pillow

# Generates city_packs/bern_pois.json and city_packs/bern.mbtiles (2.5 km walking radius)
python3 tools/pack_city.py "Bern"

# Customize radius, density, buildings, or auto-push straight to your Pixel Watch 3:
python3 tools/pack_city.py "Bern" --radius-km 3.0 --density balanced --include-buildings --push
```

If you want finer control over each step individually, use the two standalone scripts below.

### A. Sightseeing `?` Spots (`pois.json`) via `tools/fetch_pois.py`

Use the included zero-dependency Python 3 script (`tools/fetch_pois.py`) to fetch, rank, deduplicate, and format sightseeing landmarks for any city:

```bash
# By city name (uses OpenStreetMap Nominatim + Overpass)
python3 tools/fetch_pois.py --city "Zurich" -o city_packs/zurich_pois.json

# Or around a walking center point with a 3.5 km radius
python3 tools/fetch_pois.py --center 50.0875,14.4213 --radius-km 3.5 --density balanced --lang en -o city_packs/prague_pois.json

# Or with an explicit bounding box (south,west,north,east) and POI cap
python3 tools/fetch_pois.py --bbox 47.34,8.48,47.41,8.58 --max-pois 80 -o city_packs/zurich_pois.json
```

**Density modes (`--density`):**
* `curated` *(default)*: Requires `wikidata`/`wikipedia` tags—best for major landmarks without clutter.
* `balanced`: Includes notable landmarks plus all named viewpoints, museums, castles, monuments, and attractions.
* `all`: Includes every named matching tourism/historic feature (handy for smaller towns).

If you prefer exporting JSON manually from [overpass-turbo.eu](https://overpass-turbo.eu), you can still format and deduplicate it offline with `--raw-input`:

```bash
python3 tools/fetch_pois.py --raw-input export.json -o city_packs/pois.json
```

### B. Offline Dark-OLED Map Tiles (`city.mbtiles`) via `tools/build_mbtiles.py`

> **Tile Policy Note:** Never bulk-scrape `tile.openstreetmap.org`. `tools/build_mbtiles.py` blocks it by default and renders dark-OLED tiles locally from OSM geometry (or packs tiles from your own local server/QGIS export).

**Option 1 — Self-rendered dark-OLED tiles (easiest, no QGIS or API key needed):**

Requires Pillow (`pip install pillow`):

```bash
# Render zooms 13–17 for a 2.5 km walking radius around a city center
python3 tools/build_mbtiles.py render \
  --center 47.3769,8.5417 --radius-km 2.5 \
  --zooms 13-17 --format webp \
  -o city_packs/zurich.mbtiles

# Add subtle building footprints at Z16–17 (slower Overpass query)
python3 tools/build_mbtiles.py render \
  --bbox 47.36,8.52,47.39,8.56 --include-buildings \
  -o city_packs/zurich.mbtiles
```

**Option 2 — Fetch from a local TileServer-GL or custom XYZ provider (no Pillow needed):**

```bash
python3 tools/build_mbtiles.py fetch \
  --center 47.3769,8.5417 --radius-km 2.5 --zooms 13-17 \
  --url-template "http://localhost:8080/styles/dark/{z}/{x}/{y}.png" \
  -o city_packs/zurich.mbtiles
```

**Option 3 — Pack a QGIS / Maperitive `z/x/y.png` directory (no Pillow needed):**

```bash
python3 tools/build_mbtiles.py pack ./qgis_tiles -o city_packs/zurich.mbtiles
```

**Inspect any `.mbtiles` archive before pushing to your watch:**

```bash
python3 tools/build_mbtiles.py inspect city_packs/zurich.mbtiles
```

---

## 5. Pushing City Packs to the Pixel Watch 3

Once the app has been installed at least once, push your offline files directly into the app's private external directory (no extra storage permissions required):

```bash
adb shell mkdir -p /sdcard/Android/data/com.ntwey.minimap/files/maps
adb push city.mbtiles /sdcard/Android/data/com.ntwey.minimap/files/maps/
adb push pois.json /sdcard/Android/data/com.ntwey.minimap/files/maps/
```

*(Adjust `com.ntwey.minimap` to match your chosen `applicationId`.)*

---

## 6. Testing Indoors Before Going Outside

1. Launch a **Wear OS 5 Round Emulator** in Android Studio.
2. Open **Extended Controls (`...`) → Location → Routes** (or load a `.gpx` walking route through your chosen city).
3. Start playback at walking speed (~1.4 m/s) to verify:
   * Tile loading & XYZ-to-TMS alignment
   * Smooth fog-of-war clearing along your path
   * `?` landmark discovery triggers at ~35 m
   * Rotating crown zoom and Ambient Mode transitions
