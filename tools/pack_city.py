#!/usr/bin/env python3
"""All-in-one city pack generator for Wear OS Minimap.

Enter a city name and get both:
  1. `city_packs/<city>_pois.json`  — Curated Witcher-style '?' sightseeing landmarks
  2. `city_packs/<city>.mbtiles`    — Dark-OLED offline map tiles for the exact same area

Examples:
    python3 tools/pack_city.py "Bern"
    python3 tools/pack_city.py "Bern" --radius-km 3.0 --density balanced --format webp
    python3 tools/pack_city.py "Bern" --full-city --include-buildings
    python3 tools/pack_city.py "Bern" --push
    python3 tools/pack_city.py --center 46.9480,7.4474 --radius-km 2.5 --name bern
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import unicodedata
from collections import Counter
from pathlib import Path

_TOOLS_DIR = Path(__file__).resolve().parent
if str(_TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(_TOOLS_DIR))

import build_mbtiles as bm  # noqa: E402
import build_walk_graph as bwg  # noqa: E402
import fetch_pois as fp  # noqa: E402


def slugify_name(name: str) -> str:
    """Turn a city name like 'Zürich, Switzerland' into a clean filename slug."""
    primary = name.split(",", 1)[0].strip()
    normalized = unicodedata.normalize("NFKD", primary)
    ascii_only = normalized.encode("ascii", "ignore").decode("ascii").lower()
    slug = re.sub(r"[^a-z0-9]+", "_", ascii_only).strip("_")
    return slug or "city"


def resolve_city_pack_area(
    city: str | None,
    bbox_arg: str | None,
    center_arg: str | None,
    radius_km: float,
    full_city: bool,
) -> tuple[str, str, tuple[float, float], fp.BoundingBox]:
    """Return (display_label, slug, (center_lat, center_lon), bbox)."""
    if city:
        print(f"Resolving coordinates for {city!r}...")
        place = fp.geocode_city_details(city)
        bbox = place.bbox if full_city else fp.bbox_from_center(
            place.center_lat, place.center_lon, radius_km
        )
        return (
            place.display_name,
            slugify_name(city),
            (place.center_lat, place.center_lon),
            bbox,
        )

    if bbox_arg:
        bbox = fp.parse_bbox_arg(bbox_arg)
        center = ((bbox.south + bbox.north) / 2.0, (bbox.west + bbox.east) / 2.0)
        return f"bbox({bbox.to_overpass_str()})", "custom", center, bbox

    if center_arg:
        parts = [p.strip() for p in center_arg.split(",")]
        if len(parts) != 2:
            raise ValueError("--center must be formatted as lat,lon")
        lat, lon = float(parts[0]), float(parts[1])
        bbox = fp.bbox_from_center(lat, lon, radius_km)
        return f"center({lat:.4f},{lon:.4f}) r={radius_km}km", "custom", (lat, lon), bbox

    raise ValueError("Provide a city name (e.g. `pack_city.py Bern`), --center, or --bbox")


def push_pack_to_watch(
    pois_path: Path | None,
    mbtiles_path: Path | None,
    walk_graph_path: Path | None,
    package_id: str,
) -> None:
    """Push generated city pack files to a connected Pixel Watch 3 over ADB."""
    remote_dir = f"/sdcard/Android/data/{package_id}/files/maps"
    print(f"\nPushing city pack to Pixel Watch 3 ({remote_dir})...")
    # Close any open SQLite handle on the watch before overwriting .mbtiles
    subprocess.run(["adb", "shell", "am", "force-stop", package_id], check=False)
    subprocess.run(["adb", "shell", "mkdir", "-p", remote_dir], check=True)
    for local_file in (mbtiles_path, pois_path, walk_graph_path):
        if local_file is not None and local_file.exists():
            subprocess.run(
                ["adb", "push", str(local_file), f"{remote_dir}/{local_file.name}"],
                check=True,
            )
    print("Push complete! Open Minimap on your watch to load the updated city pack.")


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="One-command city pack builder: fetches sightseeing pois.json AND builds dark-OLED .mbtiles."
    )
    parser.add_argument(
        "city",
        nargs="?",
        default=None,
        help='City name to pack (e.g. "Bern", "Zurich", "Prague, Czechia").',
    )
    parser.add_argument(
        "--bbox",
        default=None,
        help="Optional explicit bounding box: south,west,north,east (overrides city lookup).",
    )
    parser.add_argument(
        "--center",
        default=None,
        help="Optional explicit center coordinate lat,lon (use with --radius-km).",
    )
    parser.add_argument(
        "--radius-km",
        type=float,
        default=1.6,
        help="Walking radius in km around city center (default: 1.6 km; ignored with --full-city).",
    )
    parser.add_argument(
        "--full-city",
        action="store_true",
        help="Use the full Nominatim municipal bounding box instead of --radius-km around city center.",
    )
    parser.add_argument(
        "--name",
        default=None,
        help="Override output filename slug & MBTiles name (default: derived from city name).",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=Path("city_packs"),
        help="Directory where <city>_pois.json and <city>.mbtiles are written (default: city_packs).",
    )

    # POI options
    parser.add_argument(
        "--density",
        choices=("curated", "balanced", "all"),
        default="balanced",
        help="Sightseeing '?' density mode (default: balanced).",
    )
    parser.add_argument(
        "--min-distance-m",
        type=float,
        default=45.0,
        help="Minimum spacing in meters between '?' markers (default: 45).",
    )
    parser.add_argument(
        "--max-pois",
        type=int,
        default=None,
        help="Optional cap on total '?' markers.",
    )
    parser.add_argument(
        "--lang",
        default=None,
        help='Preferred OSM name language code (e.g. "en", "de").',
    )

    # Tile options
    parser.add_argument(
        "--zooms",
        default="13-18",
        help='Zoom levels for offline tiles (default: "13-18" for crisp Z18.2 walking view).',
    )
    parser.add_argument(
        "--format",
        choices=("webp", "png"),
        default="webp",
        help="Tile image format (default: webp for smallest watch footprint).",
    )
    parser.add_argument(
        "--scale",
        type=int,
        choices=(1, 2),
        default=2,
        help="Tile anti-aliasing supersampling factor (default: 2).",
    )
    parser.add_argument(
        "--include-buildings",
        action="store_true",
        help="Include subtle dark building footprints at zoom 16+.",
    )
    parser.add_argument(
        "--tile-url",
        default=None,
        help="Optional custom XYZ tile URL template instead of local Pillow rendering.",
    )
    parser.add_argument(
        "--max-tiles",
        type=int,
        default=4500,
        help="Safety cap on total tiles (default: 4500).",
    )

    # Offline testing / selective steps / watch push
    parser.add_argument(
        "--skip-pois",
        action="store_true",
        help="Only build the .mbtiles archive (skip pois.json).",
    )
    parser.add_argument(
        "--skip-tiles",
        action="store_true",
        help="Only fetch pois.json (skip .mbtiles).",
    )
    parser.add_argument(
        "--raw-pois-osm",
        type=Path,
        default=None,
        help="Offline Overpass POI JSON fixture (skips network POI query).",
    )
    parser.add_argument(
        "--raw-map-osm",
        type=Path,
        default=None,
        help="Offline Overpass `out geom` JSON fixture (skips network map query).",
    )
    parser.add_argument(
        "--push",
        action="store_true",
        help="Automatically run `adb push` to transfer generated files to a connected Pixel Watch 3.",
    )
    parser.add_argument(
        "--package-id",
        default="com.ntwey.minimap",
        help="Wear OS applicationId for adb push (default: com.ntwey.minimap).",
    )
    parser.add_argument(
        "--overpass-url",
        default=None,
        help="Optional custom Overpass API interpreter URL (overrides default mirror rotation).",
    )
    parser.add_argument(
        "--source",
        choices=("auto", "overpass", "osm-api"),
        default="auto",
        help="Data backend: auto (Overpass with official OSM API fallback), overpass, or osm-api.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.skip_pois and args.skip_tiles:
        parser.error("Cannot specify both --skip-pois and --skip-tiles")

    # Fail fast before network requests if local rendering needs Pillow
    if not args.skip_tiles and args.tile_url is None:
        try:
            import PIL  # noqa: F401
        except ImportError:
            print(
                "Error: Pillow is required to render offline dark-OLED map tiles.\n"
                "Install it with:\n"
                "  pip install pillow\n"
                "Or pass --skip-tiles (POIs only) or --tile-url <custom-xyz-server>.",
                file=sys.stderr,
            )
            return 1

    area_label, auto_slug, (center_lat, center_lon), bbox = resolve_city_pack_area(
        city=args.city,
        bbox_arg=args.bbox,
        center_arg=args.center,
        radius_km=args.radius_km,
        full_city=args.full_city,
    )
    slug = slugify_name(args.name) if args.name else auto_slug
    args.out_dir.mkdir(parents=True, exist_ok=True)

    pois_path = args.out_dir / f"{slug}_pois.json"
    mbtiles_path = args.out_dir / f"{slug}.mbtiles"
    zooms = bm.parse_zooms_arg(args.zooms)
    est_tiles = bm.count_tiles_for_bbox(bbox, zooms)

    print("=" * 60)
    print(f"City Pack:   {area_label}")
    print(f"Center:      {center_lat:.6f},{center_lon:.6f}")
    print(f"BoundingBox: {bbox.to_overpass_str()}")
    if not args.skip_tiles:
        print(f"Tile plan:   {est_tiles} tiles (zooms {zooms}, format={args.format})")
    print("=" * 60)

    overpass_endpoints = [args.overpass_url] if args.overpass_url else None
    shared_osm_api_data: dict | None = None

    if args.source == "osm-api" and args.raw_pois_osm is None and args.raw_map_osm is None:
        print("\nDownloading full OSM area via official api.openstreetmap.org (used for both POIs & tiles)...")
        shared_osm_api_data = fp.fetch_osm_map_api(bbox)

    # --- Step 1: Sightseeing '?' POIs ---
    if not args.skip_pois:
        print("\n[1/3] Fetching sightseeing '?' POIs...")
        if args.raw_pois_osm is not None:
            raw_pois = json.loads(args.raw_pois_osm.read_text(encoding="utf-8"))
        elif shared_osm_api_data is not None:
            raw_pois = shared_osm_api_data
        else:
            poi_query = fp.build_overpass_query(bbox, density=args.density)
            try:
                raw_pois = fp.fetch_overpass(poi_query, endpoints=overpass_endpoints)
            except RuntimeError as exc:
                if args.source == "overpass":
                    raise
                print(
                    f"Overpass mirrors unavailable ({exc}).\n"
                    "Falling back to official OpenStreetMap /api/0.6/map.json "
                    "(will reuse this download for both POIs and map tiles)..."
                )
                shared_osm_api_data = fp.fetch_osm_map_api(bbox)
                raw_pois = shared_osm_api_data

        candidates = fp.extract_candidates(
            raw_pois, preferred_lang=args.lang, density=args.density
        )
        final_pois = fp.deduplicate_pois(
            candidates,
            min_distance_m=args.min_distance_m,
            max_pois=args.max_pois,
        )
        pois_path.write_text(
            json.dumps([p.to_dict() for p in final_pois], indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
        counts = Counter(p.category for p in final_pois)
        breakdown = ", ".join(f"{k}={v}" for k, v in sorted(counts.items())) or "none"
        print(f"  Saved {len(final_pois)} POIs ({breakdown}) -> {pois_path}")

    # --- Step 2: Offline Dark-OLED Map Tiles (.mbtiles) + Pedestrian Walk Graph ---
    walk_graph_path = args.out_dir / f"{slug}_walk_graph.json"
    produced_walk_graph: Path | None = None
    map_osm_data: dict | None = shared_osm_api_data

    if not args.skip_tiles:
        if (
            not args.skip_pois
            and args.raw_map_osm is None
            and args.tile_url is None
            and map_osm_data is None
        ):
            # Brief breather so public Overpass mirrors don't throttle back-to-back calls
            import time
            time.sleep(2.0)
        print("\n[2/3] Building dark-OLED .mbtiles...")
        if est_tiles > args.max_tiles:
            raise RuntimeError(
                f"Area requires {est_tiles} tiles, exceeding --max-tiles={args.max_tiles}. "
                "Lower --radius-km, omit --full-city, narrow --zooms, or raise --max-tiles."
            )

        if args.tile_url:
            bm.validate_tile_url_template(args.tile_url)
            fetch_args = argparse.Namespace(
                city=None,
                bbox=bbox.to_overpass_str(),
                center=None,
                radius_km=args.radius_km,
                url_template=args.tile_url,
                zooms=args.zooms,
                format=args.format,
                delay_ms=150,
                max_tiles=args.max_tiles,
                resume=True,
                name=slug,
                output=mbtiles_path,
                package_id=args.package_id,
            )
            bm.cmd_fetch(fetch_args)
        else:
            if map_osm_data is None:
                if args.raw_map_osm is not None:
                    map_osm_data = json.loads(args.raw_map_osm.read_text(encoding="utf-8"))
                elif args.source == "osm-api":
                    map_osm_data = fp.fetch_osm_map_api(bbox)
                else:
                    map_query = bm.build_map_overpass_query(
                        bbox, include_buildings=args.include_buildings
                    )
                    try:
                        map_osm_data = fp.fetch_overpass(
                            map_query, timeout=60, endpoints=overpass_endpoints
                        )
                    except RuntimeError as exc:
                        if args.source == "overpass":
                            raise
                        print(
                            f"Overpass mirrors unavailable ({exc}).\n"
                            "Falling back to official OpenStreetMap /api/0.6/map.json..."
                        )
                        map_osm_data = fp.fetch_osm_map_api(bbox)

            render_args = argparse.Namespace(
                city=None,
                bbox=bbox.to_overpass_str(),
                center=None,
                radius_km=args.radius_km,
                raw_osm=None,
                preloaded_osm_data=map_osm_data,
                zooms=args.zooms,
                format=args.format,
                scale=args.scale,
                include_buildings=args.include_buildings,
                max_tiles=args.max_tiles,
                name=slug,
                output=mbtiles_path,
                package_id=args.package_id,
                overpass_url=args.overpass_url,
                source=args.source,
            )
            bm.cmd_render(render_args)

    # --- Step 3: Offline Pedestrian Walk Graph (for on-watch A* street routing) ---
    if map_osm_data is not None:
        print("\n[3/3] Building offline pedestrian walk graph...")
        walk_graph = bwg.build_walk_graph_from_osm(map_osm_data)
        bwg.write_walk_graph(walk_graph, walk_graph_path)
        size_kb = walk_graph_path.stat().st_size / 1024.0
        print(
            f"  Saved walk graph: {len(walk_graph['nodes'])} nodes, "
            f"{len(walk_graph['edges'])} edges ({size_kb:.1f} KB) -> {walk_graph_path}"
        )
        produced_walk_graph = walk_graph_path

    # --- Push or print ADB commands ---
    produced_pois = None if args.skip_pois else pois_path
    produced_mbtiles = None if args.skip_tiles else mbtiles_path

    if args.push:
        push_pack_to_watch(produced_pois, produced_mbtiles, produced_walk_graph, args.package_id)
    else:
        remote_dir = f"/sdcard/Android/data/{args.package_id}/files/maps"
        print("\nReady! Push this city pack to your Pixel Watch 3:")
        print(f"  adb shell mkdir -p {remote_dir}")
        if produced_mbtiles is not None:
            print(f"  adb push {produced_mbtiles} {remote_dir}/{produced_mbtiles.name}")
        if produced_pois is not None:
            print(f"  adb push {produced_pois} {remote_dir}/{produced_pois.name}")
        if produced_walk_graph is not None:
            print(f"  adb push {produced_walk_graph} {remote_dir}/{produced_walk_graph.name}")

    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        print("\nCancelled.", file=sys.stderr)
        raise SystemExit(130)
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        raise SystemExit(1)
