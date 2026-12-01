#!/usr/bin/env python3
"""Build, pack, and inspect offline dark-OLED `.mbtiles` archives for Wear OS Minimap.

Supports four workflows:
  1. `render`  — Render crisp, custom dark-OLED street map tiles directly from
                 OpenStreetMap vector data (Overpass API or saved `--raw-osm` JSON)
                 using Pillow. Zero API keys or QGIS setup required.
  2. `fetch`   — Politely fetch tiles from your own XYZ server (e.g. local
                 TileServer-GL or a commercial dark-tile provider with API key).
  3. `pack`    — Pack an existing `z/x/y.{png,webp,jpg}` folder (e.g. from QGIS)
                 into a standard MBTiles 1.3 SQLite archive.
  4. `inspect` — Print metadata, zoom levels, tile counts, and size of an `.mbtiles`.

Examples:
    python3 tools/build_mbtiles.py render --center 47.3769,8.5417 --radius-km 2.5 -o city_packs/zurich.mbtiles
    python3 tools/build_mbtiles.py fetch --bbox 47.35,8.50,47.40,8.57 --url-template "http://localhost:8080/styles/dark/{z}/{x}/{y}.png" -o city_packs/zurich.mbtiles
    python3 tools/build_mbtiles.py pack ./qgis_tiles -o city_packs/zurich.mbtiles
    python3 tools/build_mbtiles.py inspect city_packs/zurich.mbtiles
"""

from __future__ import annotations

import argparse
import io
import json
import math
import sqlite3
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterator

# Ensure sibling helper imports work regardless of current working directory.
_TOOLS_DIR = Path(__file__).resolve().parent
if str(_TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(_TOOLS_DIR))

from fetch_pois import (  # noqa: E402
    BoundingBox,
    USER_AGENT,
    bbox_from_center,
    fetch_osm_map_api,
    fetch_overpass,
    geocode_city,
    parse_bbox_arg,
)

TILE_SIZE = 256
MAX_MERCATOR_LAT = 85.05112878
BLOCKED_PUBLIC_TILE_HOSTS = {
    "tile.openstreetmap.org",
    "a.tile.openstreetmap.org",
    "b.tile.openstreetmap.org",
    "c.tile.openstreetmap.org",
}

# High-contrast OLED dark palette tuned for Pixel Watch 3 readability + low power.
OLED_PALETTE: dict[str, str] = {
    "background": "#0A0D10",
    "park": "#13241B",
    "water": "#1A2B3C",
    "building": "#151C24",
    "rail": "#2C3540",
    "path": "#334155",
    "minor_road": "#475569",
    "secondary_road": "#7C8EA6",
    "major_road": "#CBD5E1",
    "road_casing": "#1E293B",
}

MAJOR_HIGHWAYS = {
    "motorway",
    "motorway_link",
    "trunk",
    "trunk_link",
    "primary",
    "primary_link",
}
SECONDARY_HIGHWAYS = {
    "secondary",
    "secondary_link",
    "tertiary",
    "tertiary_link",
}
MINOR_HIGHWAYS = {
    "unclassified",
    "residential",
    "living_street",
    "pedestrian",
    "service",
    "road",
}
PATH_HIGHWAYS = {"footway", "path", "cycleway", "steps", "bridleway", "track"}


# ---------------------------------------------------------------------------
# Web Mercator & Slippy Map math
# ---------------------------------------------------------------------------


def latlon_to_norm_mercator(lat: float, lon: float) -> tuple[float, float]:
    """Project WGS84 (lat, lon) to normalized Web Mercator (nx, ny) in [0.0, 1.0]."""
    clamped_lat = max(-MAX_MERCATOR_LAT, min(MAX_MERCATOR_LAT, lat))
    nx = (lon + 180.0) / 360.0
    lat_rad = math.radians(clamped_lat)
    ny = (1.0 - math.log(math.tan(lat_rad) + 1.0 / math.cos(lat_rad)) / math.pi) / 2.0
    return nx, ny


def latlon_to_tile(lat: float, lon: float, zoom: int) -> tuple[int, int]:
    """Convert WGS84 (lat, lon) into XYZ slippy-map tile coordinates (x, y)."""
    n = 1 << zoom
    nx, ny = latlon_to_norm_mercator(lat, lon)
    x = min(n - 1, max(0, int(nx * n)))
    y = min(n - 1, max(0, int(ny * n)))
    return x, y


def tile_to_latlon(x: int, y: int, zoom: int) -> tuple[float, float]:
    """Return the NW corner (lat, lon) of an XYZ tile."""
    n = float(1 << zoom)
    lon = x / n * 360.0 - 180.0
    lat_rad = math.atan(math.sinh(math.pi * (1.0 - 2.0 * y / n)))
    return math.degrees(lat_rad), lon


def xyz_to_tms(zoom: int, xyz_y: int) -> int:
    """Convert top-down XYZ tile Y into bottom-up MBTiles TMS row."""
    return (1 << zoom) - 1 - xyz_y


def tms_to_xyz(zoom: int, tms_y: int) -> int:
    """Convert bottom-up MBTiles TMS row back into top-down XYZ tile Y."""
    return (1 << zoom) - 1 - tms_y


def parse_zooms_arg(raw: str) -> list[int]:
    """Parse zoom specification like '13-17' or '13,15,16,17' into sorted ints."""
    zooms: set[int] = set()
    for part in raw.split(","):
        token = part.strip()
        if not token:
            continue
        if "-" in token:
            start_s, end_s = token.split("-", 1)
            start, end = int(start_s), int(end_s)
            if start > end:
                raise ValueError(f"Invalid zoom range: {token!r}")
            zooms.update(range(start, end + 1))
        else:
            zooms.add(int(token))

    if not zooms:
        raise ValueError("At least one zoom level is required")
    for z in zooms:
        if not (0 <= z <= 20):
            raise ValueError(f"Zoom level out of range [0, 20]: {z}")
    return sorted(zooms)


def tile_bounds_for_bbox(bbox: BoundingBox, zoom: int) -> tuple[int, int, int, int]:
    """Return inclusive XYZ tile range (min_x, max_x, min_y, max_y) covering bbox."""
    min_x, min_y = latlon_to_tile(bbox.north, bbox.west, zoom)
    max_x, max_y = latlon_to_tile(bbox.south, bbox.east, zoom)
    return min_x, max_x, min_y, max_y


def count_tiles_for_bbox(bbox: BoundingBox, zooms: list[int]) -> int:
    total = 0
    for z in zooms:
        min_x, max_x, min_y, max_y = tile_bounds_for_bbox(bbox, z)
        total += (max_x - min_x + 1) * (max_y - min_y + 1)
    return total


def iter_tiles_for_bbox(
    bbox: BoundingBox, zooms: list[int]
) -> Iterator[tuple[int, int, int]]:
    for z in zooms:
        min_x, max_x, min_y, max_y = tile_bounds_for_bbox(bbox, z)
        for x in range(min_x, max_x + 1):
            for y in range(min_y, max_y + 1):
                yield z, x, y


# ---------------------------------------------------------------------------
# MBTiles 1.3 SQLite Writer & Inspector
# ---------------------------------------------------------------------------


class MBTilesWriter:
    """Context manager writing standard MBTiles 1.3 SQLite archives."""

    def __init__(self, path: Path) -> None:
        self.path = path
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(str(path))
        self.conn.execute("PRAGMA journal_mode=WAL;")
        self.conn.execute("PRAGMA synchronous=NORMAL;")
        self._init_schema()

    def _init_schema(self) -> None:
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS metadata (
                name TEXT PRIMARY KEY,
                value TEXT
            );
            CREATE TABLE IF NOT EXISTS tiles (
                zoom_level INTEGER,
                tile_column INTEGER,
                tile_row INTEGER,
                tile_data BLOB
            );
            CREATE UNIQUE INDEX IF NOT EXISTS tile_index
                ON tiles (zoom_level, tile_column, tile_row);
            """
        )

    def set_metadata(self, entries: dict[str, str]) -> None:
        self.conn.executemany(
            "INSERT OR REPLACE INTO metadata (name, value) VALUES (?, ?)",
            list(entries.items()),
        )

    def has_xyz_tile(self, zoom: int, xyz_x: int, xyz_y: int) -> bool:
        tms_y = xyz_to_tms(zoom, xyz_y)
        row = self.conn.execute(
            "SELECT 1 FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
            (zoom, xyz_x, tms_y),
        ).fetchone()
        return row is not None

    def put_xyz_tile(self, zoom: int, xyz_x: int, xyz_y: int, data: bytes) -> None:
        tms_y = xyz_to_tms(zoom, xyz_y)
        self.conn.execute(
            """
            INSERT OR REPLACE INTO tiles (zoom_level, tile_column, tile_row, tile_data)
            VALUES (?, ?, ?, ?)
            """,
            (zoom, xyz_x, tms_y, sqlite3.Binary(data)),
        )

    def commit(self) -> None:
        self.conn.commit()

    def close(self) -> None:
        self.conn.commit()
        # Switch back to DELETE journal mode so the .mbtiles is a single clean file.
        self.conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")
        self.conn.execute("PRAGMA journal_mode=DELETE;")
        self.conn.close()

    def __enter__(self) -> MBTilesWriter:
        return self

    def __exit__(self, *_: Any) -> None:
        self.close()


def standard_metadata(
    name: str,
    tile_format: str,
    bbox: BoundingBox,
    zooms: list[int],
) -> dict[str, str]:
    center_lat = (bbox.south + bbox.north) / 2.0
    center_lon = (bbox.west + bbox.east) / 2.0
    default_zoom = 16 if 16 in zooms else zooms[len(zooms) // 2]
    return {
        "name": name,
        "type": "baselayer",
        "version": "1.0",
        "description": "Offline dark-OLED minimap tiles for Wear OS Minimap",
        "format": tile_format,
        "bounds": f"{bbox.west:.6f},{bbox.south:.6f},{bbox.east:.6f},{bbox.north:.6f}",
        "center": f"{center_lon:.6f},{center_lat:.6f},{default_zoom}",
        "minzoom": str(min(zooms)),
        "maxzoom": str(max(zooms)),
    }


def inspect_mbtiles(path: Path) -> dict[str, Any]:
    """Read summary statistics and metadata from an existing .mbtiles file."""
    if not path.exists():
        raise FileNotFoundError(f"MBTiles file not found: {path}")

    conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        metadata = dict(conn.execute("SELECT name, value FROM metadata").fetchall())
        zoom_rows = conn.execute(
            """
            SELECT zoom_level, COUNT(*), MIN(tile_column), MAX(tile_column),
                   MIN(tile_row), MAX(tile_row)
            FROM tiles
            GROUP BY zoom_level
            ORDER BY zoom_level
            """
        ).fetchall()
    finally:
        conn.close()

    zoom_summary = [
        {
            "zoom": int(z),
            "tiles": int(cnt),
            "x_range": (int(min_x), int(max_x)),
            "tms_y_range": (int(min_y), int(max_y)),
        }
        for z, cnt, min_x, max_x, min_y, max_y in zoom_rows
    ]
    return {
        "path": str(path),
        "size_bytes": path.stat().st_size,
        "metadata": metadata,
        "total_tiles": sum(item["tiles"] for item in zoom_summary),
        "zooms": zoom_summary,
    }


# ---------------------------------------------------------------------------
# Subcommand 1: Local dark-OLED vector-to-raster tile renderer (Pillow)
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class RenderFeature:
    """Pre-projected vector feature in normalized Web Mercator coordinates."""

    layer: str  # park, water_poly, water_line, building, rail, path, minor_road, secondary_road, major_road
    is_polygon: bool
    points: tuple[tuple[float, float], ...]
    min_x: float
    min_y: float
    max_x: float
    max_y: float


def build_map_overpass_query(
    bbox: BoundingBox,
    include_buildings: bool = False,
    timeout: int = 45,
) -> str:
    """Build a fast key-only Overpass QL query including water/park multipolygon relations."""
    box = bbox.to_overpass_str()
    clauses = [
        f'  way["natural"="water"]({box});',
        f'  relation["natural"="water"]({box});',
        f'  way["waterway"]({box});',
        f'  way["leisure"]({box});',
        f'  relation["leisure"]({box});',
        f'  way["landuse"]({box});',
        f'  relation["landuse"]({box});',
        f'  way["highway"]({box});',
        f'  way["railway"]({box});',
    ]
    if include_buildings:
        clauses.append(f'  way["building"]({box});')

    body = "\n".join(clauses)
    return f"[out:json][timeout:{timeout}];\n(\n{body}\n);\nout geom;"


def classify_osm_way(tags: dict[str, str], is_closed: bool) -> tuple[str, bool] | None:
    """Classify an OSM element's tags into (layer_name, draw_as_polygon)."""
    natural = tags.get("natural", "")
    waterway = tags.get("waterway", "")
    landuse = tags.get("landuse", "")
    leisure = tags.get("leisure", "")
    highway = tags.get("highway", "")
    railway = tags.get("railway", "")

    if natural == "water" or waterway == "riverbank" or landuse in ("reservoir", "basin"):
        return ("water_poly", True) if is_closed else ("water_line", False)
    if waterway in ("river", "canal", "stream"):
        return ("water_line", False)

    if (
        leisure in ("park", "garden", "nature_reserve", "pitch")
        or landuse in ("forest", "grass", "meadow", "recreation_ground", "cemetery")
        or natural in ("wood", "grassland", "heath")
    ):
        return ("park", True) if is_closed else None

    if tags.get("building") and is_closed:
        return ("building", True)

    if highway in MAJOR_HIGHWAYS:
        return ("major_road", False)
    if highway in SECONDARY_HIGHWAYS:
        return ("secondary_road", False)
    if highway in MINOR_HIGHWAYS:
        return ("minor_road", False)
    if highway in PATH_HIGHWAYS:
        return ("path", False)

    if railway in ("rail", "light_rail", "tram"):
        return ("rail", False)

    return None


def _geometry_to_feature(
    geom: list[dict[str, float]],
    tags: dict[str, str],
) -> RenderFeature | None:
    if len(geom) < 2:
        return None

    first, last = geom[0], geom[-1]
    is_closed = len(geom) >= 4 and (
        abs(first["lat"] - last["lat"]) < 1e-7 and abs(first["lon"] - last["lon"]) < 1e-7
    )
    classified = classify_osm_way(tags, is_closed=is_closed)
    if classified is None:
        return None
    layer, is_polygon = classified

    pts = tuple(latlon_to_norm_mercator(pt["lat"], pt["lon"]) for pt in geom)
    xs = [p[0] for p in pts]
    ys = [p[1] for p in pts]
    return RenderFeature(
        layer=layer,
        is_polygon=is_polygon,
        points=pts,
        min_x=min(xs),
        min_y=min(ys),
        max_x=max(xs),
        max_y=max(ys),
    )


def _stitch_way_rings(segments: list[list[dict[str, float]]]) -> list[list[dict[str, float]]]:
    """Stitch open outer member way segments of a multipolygon relation into closed rings."""

    def pt_key(pt: dict[str, float]) -> tuple[int, int]:
        return (round(pt["lat"] * 1e6), round(pt["lon"] * 1e6))

    closed_rings: list[list[dict[str, float]]] = []
    remaining: list[list[dict[str, float]]] = []
    for seg in segments:
        if len(seg) < 2:
            continue
        if len(seg) >= 4 and pt_key(seg[0]) == pt_key(seg[-1]):
            closed_rings.append(seg)
        else:
            remaining.append(list(seg))

    while remaining:
        ring = remaining.pop(0)
        progressed = True
        while progressed and pt_key(ring[0]) != pt_key(ring[-1]):
            progressed = False
            tail = pt_key(ring[-1])
            head = pt_key(ring[0])
            for idx, cand in enumerate(remaining):
                c_head = pt_key(cand[0])
                c_tail = pt_key(cand[-1])
                if tail == c_head:
                    ring.extend(cand[1:])
                    remaining.pop(idx)
                    progressed = True
                    break
                if tail == c_tail:
                    ring.extend(reversed(cand[:-1]))
                    remaining.pop(idx)
                    progressed = True
                    break
                if head == c_tail:
                    ring = cand[:-1] + ring
                    remaining.pop(idx)
                    progressed = True
                    break
                if head == c_head:
                    ring = list(reversed(cand[1:])) + ring
                    remaining.pop(idx)
                    progressed = True
                    break
        closed_rings.append(ring)

    return closed_rings


def parse_osm_geometry(overpass_data: dict[str, Any]) -> list[RenderFeature]:
    """Extract and pre-project drawable vector features from Overpass `out geom` JSON."""
    features: list[RenderFeature] = []
    for elem in overpass_data.get("elements", []):
        tags: dict[str, str] = elem.get("tags") or {}
        if not tags:
            continue

        elem_type = elem.get("type")
        if elem_type == "way" and elem.get("geometry"):
            feat = _geometry_to_feature(elem["geometry"], tags)
            if feat is not None:
                features.append(feat)
        elif elem_type == "relation" and elem.get("members"):
            outer_segments = [
                member["geometry"]
                for member in elem["members"]
                if member.get("role", "outer") != "inner"
                and member.get("type") == "way"
                and member.get("geometry")
            ]
            for ring in _stitch_way_rings(outer_segments):
                feat = _geometry_to_feature(ring, tags)
                if feat is not None:
                    features.append(feat)
    return features


def _road_width_px(layer: str, zoom: int, scale: int) -> int:
    base_widths: dict[str, dict[int, float]] = {
        "water_line": {13: 1.5, 14: 2.0, 15: 3.0, 16: 4.5, 17: 6.5, 18: 9.0},
        "rail": {13: 1.0, 14: 1.0, 15: 1.2, 16: 1.6, 17: 2.0, 18: 2.6},
        "path": {15: 1.0, 16: 1.3, 17: 2.0, 18: 3.0},
        "minor_road": {14: 1.0, 15: 1.6, 16: 2.6, 17: 4.2, 18: 6.5},
        "secondary_road": {13: 1.4, 14: 2.0, 15: 3.0, 16: 4.5, 17: 7.0, 18: 10.5},
        "major_road": {13: 2.2, 14: 3.0, 15: 4.4, 16: 6.4, 17: 9.5, 18: 14.0},
    }
    table = base_widths.get(layer)
    if not table:
        return 0
    clamped_z = min(max(zoom, min(table)), max(table))
    if zoom < min(table):
        return 0
    return max(1, int(round(table[clamped_z] * scale)))


def render_tile_bytes(
    zoom: int,
    xyz_x: int,
    xyz_y: int,
    features_by_layer: dict[str, list[RenderFeature]],
    tile_format: str = "png",
    scale: int = 2,
) -> bytes:
    """Render a single 256x256 dark-OLED tile to PNG or WebP bytes using Pillow."""
    try:
        from PIL import Image, ImageDraw
    except ImportError as exc:
        raise RuntimeError(
            "Pillow is required for the `render` subcommand. Install it with: pip install pillow"
        ) from exc

    n = float(1 << zoom)
    canvas_px = TILE_SIZE * scale
    # Small overlap margin so wide strokes near tile borders don't clip abruptly.
    margin = 16.0 / (TILE_SIZE * n)
    t_min_x = xyz_x / n - margin
    t_max_x = (xyz_x + 1) / n + margin
    t_min_y = xyz_y / n - margin
    t_max_y = (xyz_y + 1) / n + margin

    img = Image.new("RGB", (canvas_px, canvas_px), OLED_PALETTE["background"])
    draw = ImageDraw.Draw(img)

    def to_px(points: tuple[tuple[float, float], ...]) -> list[tuple[float, float]]:
        return [
            ((nx * n - xyz_x) * canvas_px, (ny * n - xyz_y) * canvas_px)
            for nx, ny in points
        ]

    def intersects(f: RenderFeature) -> bool:
        return not (
            f.max_x < t_min_x
            or f.min_x > t_max_x
            or f.max_y < t_min_y
            or f.min_y > t_max_y
        )

    # 1. Polygons (bottom to top)
    poly_layers: list[tuple[str, str, int]] = [
        ("park", OLED_PALETTE["park"], 12),
        ("water_poly", OLED_PALETTE["water"], 12),
        ("building", OLED_PALETTE["building"], 16),
    ]
    for layer, color, min_zoom in poly_layers:
        if zoom < min_zoom:
            continue
        for feat in features_by_layer.get(layer, ()):
            if intersects(feat):
                draw.polygon(to_px(feat.points), fill=color)

    # 2. Waterways & transit lines
    for layer, color in (
        ("water_line", OLED_PALETTE["water"]),
        ("rail", OLED_PALETTE["rail"]),
    ):
        width = _road_width_px(layer, zoom, scale)
        if width <= 0:
            continue
        for feat in features_by_layer.get(layer, ()):
            if intersects(feat):
                draw.line(to_px(feat.points), fill=color, width=width, joint="curve")

    # 3. Road casings at higher zoom levels for clean intersections
    if zoom >= 15:
        for layer in ("secondary_road", "major_road"):
            width = _road_width_px(layer, zoom, scale)
            if width <= 0:
                continue
            casing_w = width + max(2, 2 * scale)
            for feat in features_by_layer.get(layer, ()):
                if intersects(feat):
                    draw.line(
                        to_px(feat.points),
                        fill=OLED_PALETTE["road_casing"],
                        width=casing_w,
                        joint="curve",
                    )

    # 4. Road fills (minor -> major)
    for layer in ("path", "minor_road", "secondary_road", "major_road"):
        width = _road_width_px(layer, zoom, scale)
        if width <= 0:
            continue
        color = OLED_PALETTE[layer]
        for feat in features_by_layer.get(layer, ()):
            if intersects(feat):
                draw.line(to_px(feat.points), fill=color, width=width, joint="curve")

    if scale > 1:
        resampling = getattr(Image, "Resampling", Image).LANCZOS
        img = img.resize((TILE_SIZE, TILE_SIZE), resampling)

    buf = io.BytesIO()
    if tile_format == "webp":
        img.save(buf, format="WEBP", quality=82, method=4)
    else:
        # Palette quantization shrinks dark-OLED PNGs dramatically with crisp edges.
        quantized = img.quantize(colors=32, method=getattr(Image, "Quantize", Image).MEDIANCUT)
        quantized.save(buf, format="PNG", optimize=True)
    return buf.getvalue()


def cmd_render(args: argparse.Namespace) -> int:
    zooms = parse_zooms_arg(args.zooms)
    bbox, area_label = resolve_location_args(args)

    total_tiles = count_tiles_for_bbox(bbox, zooms)
    if total_tiles > args.max_tiles:
        raise RuntimeError(
            f"Requested area requires {total_tiles} tiles across zooms {zooms}, "
            f"exceeding --max-tiles={args.max_tiles}. Narrow the area/zooms or raise --max-tiles."
        )

    preloaded = getattr(args, "preloaded_osm_data", None)
    if preloaded is not None:
        osm_data = preloaded
    elif args.raw_osm is not None:
        print(f"Loading OSM geometry from {args.raw_osm}...")
        osm_data = json.loads(args.raw_osm.read_text(encoding="utf-8"))
    else:
        print(f"Area: {area_label}")
        print(f"Bounding box: {bbox.to_overpass_str()}")
        source = getattr(args, "source", "auto")
        overpass_url = getattr(args, "overpass_url", None)
        endpoints = [overpass_url] if overpass_url else None
        if source == "osm-api":
            osm_data = fetch_osm_map_api(bbox)
        else:
            query = build_map_overpass_query(
                bbox, include_buildings=args.include_buildings
            )
            print("Querying Overpass API for map geometry (single request)...")
            try:
                osm_data = fetch_overpass(query, timeout=60, endpoints=endpoints)
            except RuntimeError as exc:
                if source == "overpass":
                    raise
                print(
                    f"Overpass mirrors unavailable ({exc}).\n"
                    "Falling back to official OpenStreetMap /api/0.6/map.json..."
                )
                osm_data = fetch_osm_map_api(bbox)

    features = parse_osm_geometry(osm_data)
    features_by_layer: dict[str, list[RenderFeature]] = {}
    for feat in features:
        features_by_layer.setdefault(feat.layer, []).append(feat)

    print(
        f"Parsed {len(features)} vector features. "
        f"Rendering {total_tiles} dark-OLED {args.format.upper()} tiles (zooms {zooms})..."
    )

    name = args.name or args.output.stem
    written = 0
    with MBTilesWriter(args.output) as writer:
        writer.set_metadata(standard_metadata(name, args.format, bbox, zooms))
        for z, x, y in iter_tiles_for_bbox(bbox, zooms):
            blob = render_tile_bytes(
                z,
                x,
                y,
                features_by_layer,
                tile_format=args.format,
                scale=args.scale,
            )
            writer.put_xyz_tile(z, x, y, blob)
            written += 1
            if written % 50 == 0 or written == total_tiles:
                writer.commit()
                print(f"  Rendered {written}/{total_tiles} tiles...")

    size_mb = args.output.stat().st_size / (1024 * 1024)
    print(f"Done! Saved {written} tiles ({size_mb:.2f} MB) -> {args.output}")
    print_adb_hint(args.output, args.package_id)
    return 0


# ---------------------------------------------------------------------------
# Subcommand 2: Polite XYZ tile fetcher (zero external dependencies)
# ---------------------------------------------------------------------------


def validate_tile_url_template(url_template: str) -> None:
    for placeholder in ("{z}", "{x}", "{y}"):
        if placeholder not in url_template:
            raise ValueError(f"--url-template must include {placeholder}")
    parsed = urllib.parse.urlparse(url_template)
    host = (parsed.hostname or "").lower()
    if host in BLOCKED_PUBLIC_TILE_HOSTS:
        raise ValueError(
            "Bulk downloading from public tile.openstreetmap.org is prohibited by OSM's "
            "Tile Usage Policy. Use `render` for self-rendered dark-OLED tiles, or point "
            "`fetch` at a local TileServer-GL or commercial tile provider."
        )


def infer_format_from_url(url_template: str) -> str:
    lower = url_template.split("?", 1)[0].lower()
    if lower.endswith(".webp"):
        return "webp"
    if lower.endswith(".jpg") or lower.endswith(".jpeg"):
        return "jpg"
    return "png"


def fetch_single_tile(url: str, timeout: int = 20) -> bytes:
    last_err: Exception | None = None
    for attempt in range(3):
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.read()
        except urllib.error.HTTPError as exc:
            last_err = exc
            if exc.code in (429, 503, 504) and attempt < 2:
                time.sleep(2.0 * (attempt + 1))
                continue
            raise
        except (urllib.error.URLError, TimeoutError) as exc:
            last_err = exc
            if attempt < 2:
                time.sleep(1.5)
                continue
            raise
    raise RuntimeError(f"Failed fetching tile {url}: {last_err}")


def cmd_fetch(args: argparse.Namespace) -> int:
    validate_tile_url_template(args.url_template)
    zooms = parse_zooms_arg(args.zooms)
    bbox, area_label = resolve_location_args(args)

    total_tiles = count_tiles_for_bbox(bbox, zooms)
    if total_tiles > args.max_tiles:
        raise RuntimeError(
            f"Requested area requires {total_tiles} tiles, exceeding --max-tiles={args.max_tiles}."
        )

    tile_format = args.format or infer_format_from_url(args.url_template)
    name = args.name or args.output.stem
    delay_s = max(0.0, args.delay_ms / 1000.0)

    print(f"Area: {area_label} ({total_tiles} tiles across zooms {zooms})")
    downloaded = 0
    skipped = 0

    with MBTilesWriter(args.output) as writer:
        writer.set_metadata(standard_metadata(name, tile_format, bbox, zooms))
        for idx, (z, x, y) in enumerate(iter_tiles_for_bbox(bbox, zooms), start=1):
            if args.resume and writer.has_xyz_tile(z, x, y):
                skipped += 1
                continue
            url = args.url_template.format(z=z, x=x, y=y)
            blob = fetch_single_tile(url)
            writer.put_xyz_tile(z, x, y, blob)
            downloaded += 1
            if downloaded % 25 == 0:
                writer.commit()
                print(f"  Progress: {idx}/{total_tiles} (downloaded={downloaded}, skipped={skipped})")
            if delay_s > 0:
                time.sleep(delay_s)

    size_mb = args.output.stat().st_size / (1024 * 1024)
    print(
        f"Done! Downloaded {downloaded}, skipped {skipped} ({size_mb:.2f} MB) -> {args.output}"
    )
    print_adb_hint(args.output, args.package_id)
    return 0


# ---------------------------------------------------------------------------
# Subcommand 3: Directory-to-MBTiles packer (zero external dependencies)
# ---------------------------------------------------------------------------


def pack_tiles_directory(
    tiles_dir: Path,
    output: Path,
    name: str | None = None,
    tms_input: bool = False,
) -> tuple[int, list[int]]:
    """Pack a z/x/y.{png,webp,jpg} directory tree into an MBTiles archive."""
    if not tiles_dir.is_dir():
        raise NotADirectoryError(f"Not a directory: {tiles_dir}")

    discovered: list[tuple[int, int, int, Path]] = []
    detected_format: str | None = None

    for z_dir in sorted(tiles_dir.iterdir()):
        if not z_dir.is_dir() or not z_dir.name.isdigit():
            continue
        z = int(z_dir.name)
        for x_dir in sorted(z_dir.iterdir()):
            if not x_dir.is_dir() or not x_dir.name.isdigit():
                continue
            x = int(x_dir.name)
            for tile_file in sorted(x_dir.iterdir()):
                if not tile_file.is_file():
                    continue
                ext = tile_file.suffix.lower().lstrip(".")
                if ext not in ("png", "webp", "jpg", "jpeg"):
                    continue
                if not tile_file.stem.isdigit():
                    continue
                raw_y = int(tile_file.stem)
                xyz_y = tms_to_xyz(z, raw_y) if tms_input else raw_y
                if detected_format is None:
                    detected_format = "jpg" if ext == "jpeg" else ext
                discovered.append((z, x, xyz_y, tile_file))

    if not discovered:
        raise RuntimeError(f"No z/x/y tile images found under {tiles_dir}")

    zooms = sorted({z for z, _, _, _ in discovered})
    max_z = max(zooms)
    max_z_tiles = [(x, y) for z, x, y, _ in discovered if z == max_z]
    min_x = min(x for x, _ in max_z_tiles)
    max_x = max(x for x, _ in max_z_tiles)
    min_y = min(y for _, y in max_z_tiles)
    max_y = max(y for _, y in max_z_tiles)

    north, west = tile_to_latlon(min_x, min_y, max_z)
    south, east = tile_to_latlon(max_x + 1, max_y + 1, max_z)
    bbox = BoundingBox(south=south, west=west, north=north, east=east)

    with MBTilesWriter(output) as writer:
        writer.set_metadata(
            standard_metadata(name or output.stem, detected_format or "png", bbox, zooms)
        )
        for z, x, xyz_y, tile_file in discovered:
            writer.put_xyz_tile(z, x, xyz_y, tile_file.read_bytes())

    return len(discovered), zooms


def cmd_pack(args: argparse.Namespace) -> int:
    count, zooms = pack_tiles_directory(
        args.tiles_dir,
        args.output,
        name=args.name,
        tms_input=args.tms_input,
    )
    size_mb = args.output.stat().st_size / (1024 * 1024)
    print(f"Packed {count} tiles (zooms {zooms}, {size_mb:.2f} MB) -> {args.output}")
    print_adb_hint(args.output, args.package_id)
    return 0


# ---------------------------------------------------------------------------
# Subcommand 4: MBTiles inspector
# ---------------------------------------------------------------------------


def cmd_inspect(args: argparse.Namespace) -> int:
    info = inspect_mbtiles(args.mbtiles)
    size_mb = info["size_bytes"] / (1024 * 1024)
    print(f"File: {info['path']} ({size_mb:.2f} MB)")
    print(f"Total tiles: {info['total_tiles']}")
    print("Metadata:")
    for key, val in sorted(info["metadata"].items()):
        print(f"  {key}: {val}")
    print("Zoom levels:")
    for z in info["zooms"]:
        print(
            f"  z{z['zoom']}: {z['tiles']} tiles "
            f"(x={z['x_range'][0]}..{z['x_range'][1]}, tms_y={z['tms_y_range'][0]}..{z['tms_y_range'][1]})"
        )
    return 0


# ---------------------------------------------------------------------------
# Shared CLI plumbing
# ---------------------------------------------------------------------------


def add_location_args(parser: argparse.ArgumentParser, required: bool = True) -> None:
    loc = parser.add_mutually_exclusive_group(required=required)
    loc.add_argument("--city", help='City name to geocode via Nominatim (e.g. "Zurich").')
    loc.add_argument("--bbox", help="Explicit bounding box: south,west,north,east.")
    loc.add_argument("--center", help="Center coordinate lat,lon (use with --radius-km).")
    parser.add_argument(
        "--radius-km",
        type=float,
        default=2.5,
        help="Walking radius in km when using --center (default: 2.5).",
    )


def resolve_location_args(args: argparse.Namespace) -> tuple[BoundingBox, str]:
    if getattr(args, "city", None):
        print(f"Resolving city bounding box for {args.city!r}...")
        label, bbox = geocode_city(args.city)
        return bbox, label
    if getattr(args, "bbox", None):
        bbox = parse_bbox_arg(args.bbox)
        return bbox, f"bbox({bbox.to_overpass_str()})"
    if getattr(args, "center", None):
        parts = [p.strip() for p in args.center.split(",")]
        if len(parts) != 2:
            raise ValueError("--center must be formatted as lat,lon")
        lat, lon = float(parts[0]), float(parts[1])
        bbox = bbox_from_center(lat, lon, args.radius_km)
        return bbox, f"center({lat:.4f},{lon:.4f}) r={args.radius_km}km"
    raise ValueError("One of --city, --bbox, or --center is required")


def print_adb_hint(output: Path, package_id: str) -> None:
    print(
        "Push to Pixel Watch 3:\n"
        f"  adb push {output} /sdcard/Android/data/{package_id}/files/maps/{output.name}"
    )


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Build, fetch, pack, or inspect offline dark-OLED .mbtiles for Wear OS Minimap."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    # render
    p_render = sub.add_parser(
        "render",
        help="Render custom dark-OLED tiles from OSM geometry (Overpass or --raw-osm) using Pillow.",
    )
    add_location_args(p_render, required=True)
    p_render.add_argument(
        "--raw-osm",
        type=Path,
        default=None,
        help="Optional saved Overpass `out geom` JSON file to render completely offline.",
    )
    p_render.add_argument(
        "--zooms",
        default="13-17",
        help='Zoom levels to render, e.g. "13-17" or "13,15,16,17" (default: 13-17).',
    )
    p_render.add_argument(
        "--format",
        choices=("png", "webp"),
        default="png",
        help="Tile image format (default: png; webp is smaller on Android/Wear OS).",
    )
    p_render.add_argument(
        "--scale",
        type=int,
        choices=(1, 2),
        default=2,
        help="Supersampling factor for anti-aliasing (default: 2; use 1 for faster builds).",
    )
    p_render.add_argument(
        "--include-buildings",
        action="store_true",
        help="Include subtle dark building footprints at zoom 16+ (larger Overpass payload).",
    )
    p_render.add_argument(
        "--max-tiles",
        type=int,
        default=3000,
        help="Safety cap on total rendered tiles (default: 3000).",
    )
    p_render.add_argument("--name", default=None, help="MBTiles metadata name.")
    p_render.add_argument(
        "-o",
        "--output",
        type=Path,
        default=Path("city_packs/city.mbtiles"),
        help="Output .mbtiles path (default: city_packs/city.mbtiles).",
    )
    p_render.add_argument("--package-id", default="com.ntwey.minimap")
    p_render.add_argument(
        "--overpass-url",
        default=None,
        help="Optional custom Overpass API interpreter URL (overrides default mirror rotation).",
    )
    p_render.add_argument(
        "--source",
        choices=("auto", "overpass", "osm-api"),
        default="auto",
        help="Data backend: auto (Overpass with official OSM API fallback), overpass, or osm-api.",
    )
    p_render.set_defaults(func=cmd_render)

    # fetch
    p_fetch = sub.add_parser(
        "fetch",
        help="Politely fetch tiles from a local TileServer-GL or custom XYZ tile URL template.",
    )
    add_location_args(p_fetch, required=True)
    p_fetch.add_argument(
        "--url-template",
        required=True,
        help='XYZ tile URL template containing {z}, {x}, {y} (e.g. "http://localhost:8080/styles/dark/{z}/{x}/{y}.png").',
    )
    p_fetch.add_argument("--zooms", default="13-17")
    p_fetch.add_argument("--format", choices=("png", "webp", "jpg"), default=None)
    p_fetch.add_argument(
        "--delay-ms",
        type=int,
        default=150,
        help="Delay between tile requests in ms (default: 150).",
    )
    p_fetch.add_argument(
        "--max-tiles",
        type=int,
        default=2500,
        help="Safety cap on total tiles to download (default: 2500).",
    )
    p_fetch.add_argument(
        "--no-resume",
        dest="resume",
        action="store_false",
        default=True,
        help="Re-download tiles even if already present in output .mbtiles.",
    )
    p_fetch.add_argument("--name", default=None)
    p_fetch.add_argument(
        "-o",
        "--output",
        type=Path,
        default=Path("city_packs/city.mbtiles"),
    )
    p_fetch.add_argument("--package-id", default="com.ntwey.minimap")
    p_fetch.set_defaults(func=cmd_fetch)

    # pack
    p_pack = sub.add_parser(
        "pack",
        help="Pack a local z/x/y.{png,webp,jpg} directory (e.g. QGIS export) into .mbtiles.",
    )
    p_pack.add_argument("tiles_dir", type=Path, help="Root directory containing z/x/y images.")
    p_pack.add_argument(
        "--tms-input",
        action="store_true",
        help="Set if input y filenames already use TMS (bottom-up) numbering instead of XYZ.",
    )
    p_pack.add_argument("--name", default=None)
    p_pack.add_argument(
        "-o",
        "--output",
        type=Path,
        default=Path("city_packs/city.mbtiles"),
    )
    p_pack.add_argument("--package-id", default="com.ntwey.minimap")
    p_pack.set_defaults(func=cmd_pack)

    # inspect
    p_inspect = sub.add_parser(
        "inspect",
        help="Inspect metadata, zoom levels, and tile counts of an existing .mbtiles file.",
    )
    p_inspect.add_argument("mbtiles", type=Path, help="Path to .mbtiles file.")
    p_inspect.set_defaults(func=cmd_inspect)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        print("\nCancelled.", file=sys.stderr)
        raise SystemExit(130)
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        raise SystemExit(1)
