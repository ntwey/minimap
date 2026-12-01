#!/usr/bin/env python3
"""Build a compact offline pedestrian street graph (`walk_graph.json`) for on-watch A* routing.

Extracts walkable streets, footpaths, pedestrian zones, steps, and bridges from OSM
geometry (Overpass `out geom` or official OSM `/api/0.6/map.json`) into a lightweight
JSON graph:
    {"nodes": [[lat, lon], ...], "edges": [[u, v, dist_m], ...]}

Examples:
    python3 tools/build_walk_graph.py --center 46.9480,7.4474 --radius-km 1.5 -o city_packs/bern_walk_graph.json
    python3 tools/build_walk_graph.py --raw-osm raw_map.json -o city_packs/bern_walk_graph.json
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path
from typing import Any

_TOOLS_DIR = Path(__file__).resolve().parent
if str(_TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(_TOOLS_DIR))

import fetch_pois as fp  # noqa: E402

WALKABLE_HIGHWAYS = {
    "footway",
    "pedestrian",
    "path",
    "steps",
    "living_street",
    "residential",
    "unclassified",
    "tertiary",
    "tertiary_link",
    "secondary",
    "secondary_link",
    "primary",
    "primary_link",
    "service",
    "cycleway",
    "track",
    "road",
}

NON_WALKABLE_ACCESS = {"no", "private"}


def is_walkable_way(tags: dict[str, str]) -> bool:
    """Return True if an OSM way's tags describe a pedestrian-accessible street or footpath."""
    highway = tags.get("highway", "").lower()
    if highway not in WALKABLE_HIGHWAYS:
        return False

    foot = tags.get("foot", "").lower()
    if foot in NON_WALKABLE_ACCESS:
        return False

    access = tags.get("access", "").lower()
    if access in NON_WALKABLE_ACCESS and foot not in ("yes", "designated", "permissive"):
        return False

    # Avoid private driveways/parking aisles unless explicitly marked walkable
    if highway == "service" and tags.get("service", "").lower() in ("driveway", "parking_aisle"):
        if foot not in ("yes", "designated", "permissive"):
            return False

    return True


def _quantize(lat: float, lon: float) -> tuple[float, float]:
    # 5 decimal places (~1.1 m) cleanly merges shared road intersections while staying compact.
    return (round(lat, 5), round(lon, 5))


def build_walk_graph_from_osm(
    osm_data: dict[str, Any],
    min_segment_m: float = 10.0,
) -> dict[str, Any]:
    """Convert Overpass `out geom` or converted OSM API elements into a compact walk graph."""
    walkable_polylines: list[list[tuple[float, float]]] = []
    coord_usage: Counter[tuple[float, float]] = Counter()

    for elem in osm_data.get("elements", []):
        if elem.get("type") != "way":
            continue
        tags: dict[str, str] = elem.get("tags") or {}
        if not is_walkable_way(tags):
            continue
        geom = elem.get("geometry")
        if not geom or len(geom) < 2:
            continue

        pts: list[tuple[float, float]] = []
        for pt in geom:
            q = _quantize(float(pt["lat"]), float(pt["lon"]))
            if not pts or pts[-1] != q:
                pts.append(q)
        if len(pts) < 2:
            continue

        walkable_polylines.append(pts)
        # Track how many ways touch each vertex so all intersections & endpoints are preserved.
        for q in set(pts):
            coord_usage[q] += 1
        coord_usage[pts[0]] += 1
        coord_usage[pts[-1]] += 1

    # Simplify dense intermediate shape points (< min_segment_m) while keeping all intersections.
    node_to_idx: dict[tuple[float, float], int] = {}
    nodes: list[list[float]] = []
    edge_map: dict[tuple[int, int], int] = {}

    def get_node_idx(coord: tuple[float, float]) -> int:
        idx = node_to_idx.get(coord)
        if idx is None:
            idx = len(nodes)
            node_to_idx[coord] = idx
            nodes.append([coord[0], coord[1]])
        return idx

    for pts in walkable_polylines:
        simplified: list[tuple[float, float]] = [pts[0]]
        for idx in range(1, len(pts)):
            curr = pts[idx]
            is_endpoint_or_junction = idx == len(pts) - 1 or coord_usage[curr] > 1
            dist = fp.haversine_m(simplified[-1][0], simplified[-1][1], curr[0], curr[1])
            if is_endpoint_or_junction or dist >= min_segment_m:
                if curr != simplified[-1]:
                    simplified.append(curr)

        for a, b in zip(simplified, simplified[1:]):
            u = get_node_idx(a)
            v = get_node_idx(b)
            if u == v:
                continue
            key = (u, v) if u < v else (v, u)
            dist_m = max(1, int(round(fp.haversine_m(a[0], a[1], b[0], b[1]))))
            existing = edge_map.get(key)
            if existing is None or dist_m < existing:
                edge_map[key] = dist_m

    edges = [[u, v, d] for (u, v), d in sorted(edge_map.items())]
    return {"nodes": nodes, "edges": edges}


def build_walk_overpass_query(bbox: fp.BoundingBox, timeout: int = 45) -> str:
    box = bbox.to_overpass_str()
    return f'[out:json][timeout:{timeout}];\n(\n  way["highway"]({box});\n);\nout geom;'


def write_walk_graph(graph: dict[str, Any], output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        json.dumps(graph, separators=(",", ":")),
        encoding="utf-8",
    )


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Build an offline pedestrian walk_graph.json for on-watch A* routing."
    )
    loc = parser.add_mutually_exclusive_group(required=True)
    loc.add_argument("--city", help='City name to geocode (e.g. "Bern").')
    loc.add_argument("--bbox", help="Explicit bounding box: south,west,north,east.")
    loc.add_argument("--center", help="Center coordinate lat,lon (use with --radius-km).")
    loc.add_argument(
        "--raw-osm",
        type=Path,
        help="Build graph offline from a saved Overpass `out geom` JSON file.",
    )
    parser.add_argument("--radius-km", type=float, default=2.0)
    parser.add_argument("--min-segment-m", type=float, default=10.0)
    parser.add_argument(
        "--source",
        choices=("auto", "overpass", "osm-api"),
        default="auto",
    )
    parser.add_argument("--overpass-url", default=None)
    parser.add_argument(
        "-o",
        "--output",
        type=Path,
        default=Path("city_packs/walk_graph.json"),
    )
    parser.add_argument("--package-id", default="com.ntwey.minimap")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.raw_osm is not None:
        osm_data = json.loads(args.raw_osm.read_text(encoding="utf-8"))
    else:
        if args.city:
            place = fp.geocode_city_details(args.city)
            bbox = fp.bbox_from_center(place.center_lat, place.center_lon, args.radius_km)
        elif args.bbox:
            bbox = fp.parse_bbox_arg(args.bbox)
        else:
            parts = [p.strip() for p in args.center.split(",")]
            if len(parts) != 2:
                parser.error("--center must be formatted as lat,lon")
            bbox = fp.bbox_from_center(float(parts[0]), float(parts[1]), args.radius_km)

        endpoints = [args.overpass_url] if args.overpass_url else None
        if args.source == "osm-api":
            osm_data = fp.fetch_osm_map_api(bbox)
        else:
            query = build_walk_overpass_query(bbox)
            try:
                osm_data = fp.fetch_overpass(query, endpoints=endpoints)
            except RuntimeError as exc:
                if args.source == "overpass":
                    raise
                print(f"Overpass unavailable ({exc}); falling back to official OSM API...")
                osm_data = fp.fetch_osm_map_api(bbox)

    graph = build_walk_graph_from_osm(osm_data, min_segment_m=args.min_segment_m)
    write_walk_graph(graph, args.output)
    size_kb = args.output.stat().st_size / 1024.0
    print(
        f"Saved walk graph: {len(graph['nodes'])} nodes, {len(graph['edges'])} edges "
        f"({size_kb:.1f} KB) -> {args.output}"
    )
    print(
        "Push to Pixel Watch 3:\n"
        f"  adb push {args.output} /sdcard/Android/data/{args.package_id}/files/maps/{args.output.name}"
    )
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
