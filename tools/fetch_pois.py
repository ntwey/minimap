#!/usr/bin/env python3
"""Generate an offline Witcher-style sightseeing `pois.json` for any city.

Queries OpenStreetMap's Nominatim + Overpass APIs (or parses a saved Overpass
JSON export) using only the Python 3 standard library, deduplicates nearby
overlapping landmarks, and outputs the compact schema expected by the Wear OS
Minimap app.

Examples:
    python3 tools/fetch_pois.py --city "Zurich" -o city_packs/zurich_pois.json
    python3 tools/fetch_pois.py --center 50.0875,14.4213 --radius-km 3.5 --density balanced
    python3 tools/fetch_pois.py --bbox 47.34,8.48,47.41,8.58 --max-pois 80 --lang en
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Any

USER_AGENT = "MinimapWearOS-POIFetcher/1.0 (+https://github.com/ntwey/minimap)"
NOMINATIM_URL = "https://nominatim.openstreetmap.org/search"
OVERPASS_ENDPOINTS = (
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
)

EARTH_RADIUS_M = 6_371_000.0
MAX_HINT_LENGTH = 90

# Category priority used when deduplicating overlapping OSM features and
# ranking POIs when --max-pois is set.
CATEGORY_WEIGHTS: dict[str, int] = {
    "castle": 50,
    "viewpoint": 45,
    "monument": 40,
    "museum": 35,
    "historic": 30,
    "attraction": 25,
    "artwork": 20,
}

CATEGORY_DEFAULT_HINTS: dict[str, str] = {
    "castle": "Historic castle or fortification",
    "viewpoint": "Scenic viewpoint",
    "monument": "Notable monument or landmark",
    "museum": "Museum or exhibition",
    "historic": "Historic site",
    "attraction": "Sightseeing attraction",
    "artwork": "Public artwork",
}


@dataclass(frozen=True)
class BoundingBox:
    """Geographic bounding box in WGS84 degrees (south, west, north, east)."""

    south: float
    west: float
    north: float
    east: float

    def to_overpass_str(self) -> str:
        return f"{self.south:.6f},{self.west:.6f},{self.north:.6f},{self.east:.6f}"

    def validate(self) -> None:
        if not (-90.0 <= self.south < self.north <= 90.0):
            raise ValueError(
                f"Invalid latitude bounds: south={self.south}, north={self.north}"
            )
        if not (-180.0 <= self.west < self.east <= 180.0):
            raise ValueError(
                f"Invalid longitude bounds: west={self.west}, east={self.east}"
            )


@dataclass(frozen=True)
class PoiCandidate:
    """Internal representation of a parsed POI before final serialization."""

    id: str
    name: str
    category: str
    lat: float
    lon: float
    hint: str
    score: int

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "category": self.category,
            "lat": round(self.lat, 6),
            "lon": round(self.lon, 6),
            "hint": self.hint,
        }


def parse_bbox_arg(raw: str) -> BoundingBox:
    parts = [p.strip() for p in raw.split(",")]
    if len(parts) != 4:
        raise ValueError("Bounding box must have 4 comma-separated floats: south,west,north,east")
    bbox = BoundingBox(*(float(p) for p in parts))
    bbox.validate()
    return bbox


def bbox_from_center(lat: float, lon: float, radius_km: float) -> BoundingBox:
    if radius_km <= 0:
        raise ValueError("--radius-km must be positive")
    lat_delta = (radius_km * 1000.0) / 111_320.0
    cos_lat = max(math.cos(math.radians(lat)), 0.01)
    lon_delta = (radius_km * 1000.0) / (111_320.0 * cos_lat)
    bbox = BoundingBox(
        south=max(-90.0, lat - lat_delta),
        west=max(-180.0, lon - lon_delta),
        north=min(90.0, lat + lat_delta),
        east=min(180.0, lon + lon_delta),
    )
    bbox.validate()
    return bbox


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """Compute great-circle distance in meters between two WGS84 points."""
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlambda = math.radians(lon2 - lon1)

    a = (
        math.sin(dphi / 2.0) ** 2
        + math.cos(phi1) * math.cos(phi2) * math.sin(dlambda / 2.0) ** 2
    )
    return 2.0 * EARTH_RADIUS_M * math.asin(min(1.0, math.sqrt(a)))


@dataclass(frozen=True)
class GeocodedPlace:
    """Resolved city metadata from OpenStreetMap Nominatim."""

    display_name: str
    center_lat: float
    center_lon: float
    bbox: BoundingBox


def geocode_city_details(city: str, timeout: int = 20) -> GeocodedPlace:
    """Resolve a city name to display name, center coordinates, and bounding box via Nominatim."""
    params = urllib.parse.urlencode(
        {
            "q": city,
            "format": "jsonv2",
            "limit": 1,
            "addressdetails": 0,
        }
    )
    req = urllib.request.Request(
        f"{NOMINATIM_URL}?{params}",
        headers={"User-Agent": USER_AGENT, "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        results = json.loads(resp.read().decode("utf-8"))

    if not results:
        raise RuntimeError(f"City not found via Nominatim: {city!r}")

    top = results[0]
    south, north, west, east = (float(v) for v in top["boundingbox"])
    bbox = BoundingBox(south=south, west=west, north=north, east=east)
    bbox.validate()
    center_lat = float(top.get("lat", (south + north) / 2.0))
    center_lon = float(top.get("lon", (west + east) / 2.0))
    return GeocodedPlace(
        display_name=top.get("display_name", city),
        center_lat=center_lat,
        center_lon=center_lon,
        bbox=bbox,
    )


def geocode_city(city: str, timeout: int = 20) -> tuple[str, BoundingBox]:
    """Resolve a city name to a display label and bounding box via Nominatim."""
    place = geocode_city_details(city, timeout=timeout)
    return place.display_name, place.bbox


def bbox_for_pois(pois: list[PoiCandidate], padding_m: float = 350.0) -> BoundingBox | None:
    """Compute a tight bounding box around POIs with a walking margin in meters."""
    if not pois:
        return None
    min_lat = min(p.lat for p in pois)
    max_lat = max(p.lat for p in pois)
    min_lon = min(p.lon for p in pois)
    max_lon = max(p.lon for p in pois)
    mid_lat = (min_lat + max_lat) / 2.0
    lat_pad = padding_m / 111_320.0
    lon_pad = padding_m / (111_320.0 * max(math.cos(math.radians(mid_lat)), 0.01))
    bbox = BoundingBox(
        south=max(-90.0, min_lat - lat_pad),
        west=max(-180.0, min_lon - lon_pad),
        north=min(90.0, max_lat + lat_pad),
        east=min(180.0, max_lon + lon_pad),
    )
    bbox.validate()
    return bbox


def build_overpass_query(bbox: BoundingBox, density: str = "curated", timeout: int = 60) -> str:
    """Build an Overpass QL query tuned for sightseeing '?' discovery markers."""
    box = bbox.to_overpass_str()
    tourism_regex = "^(attraction|viewpoint|museum|artwork|gallery)$"
    historic_regex = "^(monument|castle|ruins|city_gate|memorial|archaeological_site|tower|palace)$"

    if density == "curated":
        clauses = [
            f'  nwr["tourism"~"{tourism_regex}"]["name"]["wikidata"]({box});',
            f'  nwr["tourism"~"{tourism_regex}"]["name"]["wikipedia"]({box});',
            f'  nwr["historic"~"{historic_regex}"]["name"]["wikidata"]({box});',
            f'  nwr["historic"~"{historic_regex}"]["name"]["wikipedia"]({box});',
            f'  nwr["amenity"="fountain"]["name"]["wikidata"]({box});',
        ]
    elif density == "balanced":
        clauses = [
            f'  nwr["tourism"~"^(viewpoint|museum|attraction)$"]["name"]({box});',
            f'  nwr["tourism"~"^(artwork|gallery)$"]["name"]["wikidata"]({box});',
            f'  nwr["historic"~"^(castle|monument|ruins|city_gate|palace)$"]["name"]({box});',
            f'  nwr["historic"~"^(memorial|archaeological_site|tower)$"]["name"]["wikidata"]({box});',
        ]
    elif density == "all":
        clauses = [
            f'  nwr["tourism"~"{tourism_regex}"]["name"]({box});',
            f'  nwr["historic"~"{historic_regex}"]["name"]({box});',
        ]
    else:
        raise ValueError(f"Unsupported density mode: {density!r}")

    body = "\n".join(clauses)
    return f"[out:json][timeout:{timeout}];\n(\n{body}\n);\nout center tags;"


def fetch_overpass(query: str, timeout: int = 90) -> dict[str, Any]:
    """Execute an Overpass QL query with automatic mirror fallback."""
    encoded = urllib.parse.urlencode({"data": query}).encode("utf-8")
    last_error: Exception | None = None

    for endpoint in OVERPASS_ENDPOINTS:
        for attempt in range(2):
            req = urllib.request.Request(
                endpoint,
                data=encoded,
                method="POST",
                headers={
                    "User-Agent": USER_AGENT,
                    "Content-Type": "application/x-www-form-urlencoded; charset=utf-8",
                    "Accept": "application/json",
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    return json.loads(resp.read().decode("utf-8"))
            except urllib.error.HTTPError as exc:
                last_error = exc
                if exc.code in (429, 504, 503) and attempt == 0:
                    time.sleep(3.0)
                    continue
                break
            except (urllib.error.URLError, TimeoutError) as exc:
                last_error = exc
                break

    raise RuntimeError(f"All Overpass API endpoints failed: {last_error}") from last_error


def normalize_category(tags: dict[str, str]) -> str:
    """Map raw OSM tourism/historic tags into a compact watch-icon category."""
    historic = tags.get("historic", "").lower()
    tourism = tags.get("tourism", "").lower()

    if historic in ("castle", "palace", "fort"):
        return "castle"
    if tourism == "viewpoint":
        return "viewpoint"
    if tourism in ("museum", "gallery"):
        return "museum"
    if historic in ("monument", "memorial", "city_gate", "tower"):
        return "monument"
    if tourism == "artwork":
        return "artwork"
    if historic in ("ruins", "archaeological_site") or historic:
        return "historic"
    return "attraction"


def truncate_text(text: str, max_len: int = MAX_HINT_LENGTH) -> str:
    cleaned = " ".join(text.split())
    if len(cleaned) <= max_len:
        return cleaned
    return cleaned[: max_len - 1].rstrip(" ,;:-") + "…"


def build_hint(tags: dict[str, str], category: str) -> str:
    """Build a short, watch-friendly hint line from OSM metadata tags."""
    for key in ("short_description", "description", "description:en"):
        if tags.get(key):
            return truncate_text(tags[key])

    parts: list[str] = []
    subtype = tags.get("historic") or tags.get("tourism") or tags.get("artwork_type")
    if subtype and subtype not in ("yes", "attraction"):
        parts.append(subtype.replace("_", " ").capitalize())
    else:
        parts.append(CATEGORY_DEFAULT_HINTS.get(category, "Sightseeing landmark"))

    start_date = tags.get("start_date") or tags.get("year_of_construction")
    if start_date:
        parts.append(f"({start_date})")

    creator = tags.get("artist_name") or tags.get("architect")
    if creator:
        parts.append(f"by {creator}")

    return truncate_text(" ".join(parts))


def score_poi(tags: dict[str, str], category: str) -> int:
    """Rank POI notability so the best landmarks win deduplication and caps."""
    score = CATEGORY_WEIGHTS.get(category, 20)
    if "wikipedia" in tags:
        score += 30
    if "wikidata" in tags:
        score += 20
    if tags.get("description") or tags.get("short_description"):
        score += 10
    if tags.get("heritage") or tags.get("unesco"):
        score += 25
    if tags.get("website") or tags.get("opening_hours"):
        score += 5
    return score


def extract_candidates(
    overpass_data: dict[str, Any],
    preferred_lang: str | None = None,
) -> list[PoiCandidate]:
    """Convert raw Overpass elements into validated PoiCandidate records."""
    candidates: list[PoiCandidate] = []
    seen_ids: set[str] = set()

    for elem in overpass_data.get("elements", []):
        tags: dict[str, str] = elem.get("tags") or {}
        name = (
            tags.get(f"name:{preferred_lang}") if preferred_lang else None
        ) or tags.get("name")
        if not name or not name.strip():
            continue

        lat = elem.get("lat")
        lon = elem.get("lon")
        if lat is None or lon is None:
            center = elem.get("center") or {}
            lat = center.get("lat")
            lon = center.get("lon")
        if lat is None or lon is None:
            continue

        elem_type = elem.get("type", "node")
        elem_id = elem.get("id")
        poi_id = f"osm_{elem_type}_{elem_id}"
        if poi_id in seen_ids:
            continue
        seen_ids.add(poi_id)

        category = normalize_category(tags)
        hint = build_hint(tags, category)
        score = score_poi(tags, category)

        candidates.append(
            PoiCandidate(
                id=poi_id,
                name=" ".join(name.split()),
                category=category,
                lat=float(lat),
                lon=float(lon),
                hint=hint,
                score=score,
            )
        )

    return candidates


def deduplicate_pois(
    candidates: list[PoiCandidate],
    min_distance_m: float = 45.0,
    max_pois: int | None = None,
) -> list[PoiCandidate]:
    """Keep highest-scoring POIs while suppressing nearby overlapping markers."""
    ranked = sorted(candidates, key=lambda p: (-p.score, p.name.lower(), p.id))
    kept: list[PoiCandidate] = []
    seen_names: set[str] = set()

    for candidate in ranked:
        norm_name = candidate.name.lower()
        if norm_name in seen_names:
            continue

        if min_distance_m > 0 and any(
            haversine_m(candidate.lat, candidate.lon, other.lat, other.lon) < min_distance_m
            for other in kept
        ):
            continue

        kept.append(candidate)
        seen_names.add(norm_name)

        if max_pois is not None and len(kept) >= max_pois:
            break

    # Deterministic output ordering for clean diffs
    return sorted(kept, key=lambda p: (p.name.lower(), p.id))


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Generate an offline pois.json sightseeing file for the Wear OS Minimap."
    )

    location = parser.add_mutually_exclusive_group(required=True)
    location.add_argument(
        "--city",
        help='City name to geocode via Nominatim (e.g. "Zurich" or "Prague, Czechia").',
    )
    location.add_argument(
        "--bbox",
        help="Explicit bounding box: south,west,north,east (WGS84 decimal degrees).",
    )
    location.add_argument(
        "--center",
        help="Center coordinate lat,lon (use with --radius-km).",
    )
    location.add_argument(
        "--raw-input",
        type=Path,
        help="Parse a previously downloaded Overpass JSON file offline (skips network calls).",
    )

    parser.add_argument(
        "--radius-km",
        type=float,
        default=4.0,
        help="Radius in kilometers when using --center (default: 4.0).",
    )
    parser.add_argument(
        "--density",
        choices=("curated", "balanced", "all"),
        default="curated",
        help="Sightseeing filtering strictness (default: curated).",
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
        help="Optional cap on total POIs, keeping the most notable spots.",
    )
    parser.add_argument(
        "--lang",
        default=None,
        help='Preferred OSM name language code (e.g. "en", "de"). Falls back to local name.',
    )
    parser.add_argument(
        "-o",
        "--output",
        type=Path,
        default=Path("city_packs/pois.json"),
        help="Output JSON file path (default: city_packs/pois.json).",
    )
    parser.add_argument(
        "--package-id",
        default="com.ntwey.minimap",
        help="Wear OS applicationId used in the printed adb push hint.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    if args.max_pois is not None and args.max_pois <= 0:
        parser.error("--max-pois must be a positive integer")

    resolved_bbox: BoundingBox | None = None
    center_coords: tuple[float, float] | None = None

    if args.raw_input is not None:
        raw_data = json.loads(args.raw_input.read_text(encoding="utf-8"))
        area_label = str(args.raw_input)
    else:
        if args.city:
            print(f"Resolving city bounding box for {args.city!r}...")
            place = geocode_city_details(args.city)
            area_label = place.display_name
            resolved_bbox = place.bbox
            center_coords = (place.center_lat, place.center_lon)
        elif args.bbox:
            resolved_bbox = parse_bbox_arg(args.bbox)
            area_label = f"bbox({resolved_bbox.to_overpass_str()})"
            center_coords = (
                (resolved_bbox.south + resolved_bbox.north) / 2.0,
                (resolved_bbox.west + resolved_bbox.east) / 2.0,
            )
        else:
            parts = [p.strip() for p in args.center.split(",")]
            if len(parts) != 2:
                parser.error("--center must be formatted as lat,lon")
            lat, lon = float(parts[0]), float(parts[1])
            resolved_bbox = bbox_from_center(lat, lon, args.radius_km)
            area_label = f"center({lat:.4f},{lon:.4f}) r={args.radius_km}km"
            center_coords = (lat, lon)

        print(f"Area: {area_label}")
        print(f"Center coordinates: {center_coords[0]:.6f},{center_coords[1]:.6f}")
        print(f"Query bounding box: {resolved_bbox.to_overpass_str()} (density={args.density})")
        query = build_overpass_query(resolved_bbox, density=args.density)
        print("Querying Overpass API...")
        raw_data = fetch_overpass(query)

    candidates = extract_candidates(raw_data, preferred_lang=args.lang)
    final_pois = deduplicate_pois(
        candidates,
        min_distance_m=args.min_distance_m,
        max_pois=args.max_pois,
    )

    args.output.parent.mkdir(parents=True, exist_ok=True)
    payload = [poi.to_dict() for poi in final_pois]
    args.output.write_text(
        json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    counts = Counter(p.category for p in final_pois)
    breakdown = ", ".join(f"{cat}={n}" for cat, n in sorted(counts.items())) or "none"
    print(
        f"Saved {len(final_pois)} sightseeing POIs "
        f"(from {len(candidates)} raw candidates) -> {args.output}"
    )
    print(f"Categories: {breakdown}")

    tile_bbox = bbox_for_pois(final_pois) or resolved_bbox
    if tile_bbox is not None:
        tile_center_lat = (
            center_coords[0]
            if center_coords is not None
            else (tile_bbox.south + tile_bbox.north) / 2.0
        )
        tile_center_lon = (
            center_coords[1]
            if center_coords is not None
            else (tile_bbox.west + tile_bbox.east) / 2.0
        )
        mbtiles_out = args.output.with_name(
            args.output.stem.replace("_pois", "") + ".mbtiles"
        )
        print(
            "\nCoordinates for map tiles:\n"
            f"  Center (lat,lon):            {tile_center_lat:.6f},{tile_center_lon:.6f}\n"
            f"  Tile bbox (s,w,n,e):         {tile_bbox.to_overpass_str()}\n"
            "Render matching dark-OLED tiles:\n"
            f"  python3 tools/build_mbtiles.py render --bbox {tile_bbox.to_overpass_str()} "
            f"--format webp -o {mbtiles_out}"
        )

    print(
        "Push POIs to Pixel Watch 3:\n"
        f"  adb push {args.output} /sdcard/Android/data/{args.package_id}/files/maps/pois.json"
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
