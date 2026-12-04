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
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    "https://overpass-api.de/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
    "https://lz4.overpass-api.de/api/interpreter",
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


SUPPORTED_NAME_LANGS = ("en", "de", "fr", "it", "es", "ja", "zh")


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
    localized_names: tuple[tuple[str, str], ...] = ()

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "id": self.id,
            "name": self.name,
            "category": self.category,
            "lat": round(self.lat, 6),
            "lon": round(self.lon, 6),
            "hint": self.hint,
        }
        if self.localized_names:
            out["names"] = dict(self.localized_names)
        return out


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


PHOTON_URL = "https://photon.komoot.io/api/"


def _geocode_via_photon(city: str, timeout: int = 20) -> GeocodedPlace:
    params = urllib.parse.urlencode({"q": city, "limit": 1})
    req = urllib.request.Request(
        f"{PHOTON_URL}?{params}",
        headers={"User-Agent": USER_AGENT, "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))

    features = data.get("features") or []
    if not features:
        raise RuntimeError(f"City not found via Photon: {city!r}")

    feat = features[0]
    lon, lat = (float(v) for v in feat["geometry"]["coordinates"])
    props = feat.get("properties") or {}
    extent = props.get("extent")
    if extent and len(extent) == 4:
        # Photon extent order: [west, north, east, south]
        west, north, east, south = (float(v) for v in extent)
        bbox = BoundingBox(south=south, west=west, north=north, east=east)
        bbox.validate()
    else:
        bbox = bbox_from_center(lat, lon, radius_km=3.0)

    label_parts = [p for p in (props.get("name"), props.get("state"), props.get("country")) if p]
    return GeocodedPlace(
        display_name=", ".join(label_parts) or city,
        center_lat=lat,
        center_lon=lon,
        bbox=bbox,
    )


def geocode_city_details(city: str, timeout: int = 20) -> GeocodedPlace:
    """Resolve a city name to display name, center coordinates, and bounding box (Nominatim + Photon fallback)."""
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
    try:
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
    except (urllib.error.HTTPError, urllib.error.URLError, TimeoutError):
        return _geocode_via_photon(city, timeout=timeout)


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


CURATED_TOURISM = {"attraction", "viewpoint", "museum", "artwork", "gallery"}
CURATED_HISTORIC = {
    "monument",
    "castle",
    "ruins",
    "city_gate",
    "memorial",
    "archaeological_site",
    "tower",
    "palace",
}
BALANCED_TOURISM_NO_WIKI = {"attraction", "viewpoint", "museum"}
BALANCED_HISTORIC_NO_WIKI = {"castle", "monument", "ruins", "city_gate", "palace", "tower"}


def matches_density(tags: dict[str, str], density: str = "all") -> bool:
    """Filter OSM elements locally by sightseeing density mode (keeps Overpass queries tiny & fast)."""
    tourism = tags.get("tourism", "").lower()
    historic = tags.get("historic", "").lower()
    has_wiki = bool(tags.get("wikidata") or tags.get("wikipedia"))

    is_sightseeing = (tourism in CURATED_TOURISM) or (historic in CURATED_HISTORIC)
    if not is_sightseeing:
        return False

    if density == "curated":
        return has_wiki
    if density == "balanced":
        return (
            has_wiki
            or tourism in BALANCED_TOURISM_NO_WIKI
            or historic in BALANCED_HISTORIC_NO_WIKI
        )
    if density == "all":
        return True
    raise ValueError(f"Unsupported density mode: {density!r}")


def build_overpass_query(bbox: BoundingBox, density: str = "curated", timeout: int = 30) -> str:
    """Build a fast key-only Overpass QL query including relations; density filtering runs locally."""
    if density not in ("curated", "balanced", "all"):
        raise ValueError(f"Unsupported density mode: {density!r}")
    box = bbox.to_overpass_str()
    return (
        f"[out:json][timeout:{timeout}];\n"
        "(\n"
        f'  node["tourism"]({box});\n'
        f'  way["tourism"]({box});\n'
        f'  relation["tourism"]({box});\n'
        f'  node["historic"]({box});\n'
        f'  way["historic"]({box});\n'
        f'  relation["historic"]({box});\n'
        ");\n"
        "out center tags;"
    )


OSM_MAP_API_URL = "https://api.openstreetmap.org/api/0.6/map.json"


def fetch_overpass(
    query: str,
    timeout: int = 35,
    endpoints: tuple[str, ...] | list[str] | None = None,
) -> dict[str, Any]:
    """Execute an Overpass QL query with automatic mirror fallback and transient retry."""
    encoded = urllib.parse.urlencode({"data": query}).encode("utf-8")
    targets = tuple(endpoints) if endpoints else OVERPASS_ENDPOINTS
    errors: list[str] = []

    for endpoint in targets:
        print(f"  -> Querying {endpoint} ...")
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
            t0 = time.monotonic()
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    raw = resp.read().decode("utf-8", errors="replace")
                    data = json.loads(raw)
                    if "elements" not in data:
                        raise RuntimeError("Overpass response missing 'elements' field")
                    return data
            except urllib.error.HTTPError as exc:
                elapsed = time.monotonic() - t0
                if exc.code in (429, 503, 504) and attempt == 0 and elapsed < 12.0:
                    print(f"     Mirror busy (HTTP {exc.code}), retrying in 2s...")
                    time.sleep(2.0)
                    continue
                msg = f"{endpoint} -> HTTP {exc.code} {exc.reason}"
                print(f"     Mirror failed ({exc.code}), trying next...")
                errors.append(msg)
                break
            except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, RuntimeError) as exc:
                msg = f"{endpoint} -> {exc}"
                print(f"     Mirror failed ({exc}), trying next...")
                errors.append(msg)
                break

    detail = "; ".join(errors)
    raise RuntimeError(f"All Overpass API endpoints failed: {detail}")


def _compute_geometry_centroid(geom: list[dict[str, float]]) -> tuple[float, float]:
    """Compute polygon area centroid for closed ways (dropping duplicate closing vertex),
    falling back to mean of unique vertices for open ways or degenerate rings."""
    if len(geom) >= 4 and geom[0]["lat"] == geom[-1]["lat"] and geom[0]["lon"] == geom[-1]["lon"]:
        ring = geom[:-1]
        area2 = 0.0
        cx = 0.0
        cy = 0.0
        n = len(ring)
        for i in range(n):
            x0, y0 = ring[i]["lon"], ring[i]["lat"]
            x1, y1 = ring[(i + 1) % n]["lon"], ring[(i + 1) % n]["lat"]
            cross = x0 * y1 - x1 * y0
            area2 += cross
            cx += (x0 + x1) * cross
            cy += (y0 + y1) * cross
        if abs(area2) > 1e-12:
            return (cy / (3.0 * area2), cx / (3.0 * area2))
        return (
            sum(pt["lat"] for pt in ring) / len(ring),
            sum(pt["lon"] for pt in ring) / len(ring),
        )

    return (
        sum(pt["lat"] for pt in geom) / len(geom),
        sum(pt["lon"] for pt in geom) / len(geom),
    )


def convert_osm_api_elements(raw_elements: list[dict[str, Any]]) -> dict[str, Any]:
    """Convert raw OSM /api/0.6/map.json elements into Overpass-compatible elements.

    Resolves way node IDs into inline `geometry` and polygon-centroid `center` dicts, and
    reconstructs tagged relations (e.g. rivers, large parks, multipolygon landmarks) with
    member way geometries and centroids.
    """
    node_coords: dict[int, tuple[float, float]] = {}
    tagged_nodes: dict[int, dict[str, Any]] = {}
    way_nodes: dict[int, list[int]] = {}
    tagged_ways: dict[int, dict[str, Any]] = {}
    tagged_relations: dict[int, dict[str, Any]] = {}

    for elem in raw_elements:
        etype = elem.get("type")
        eid = elem.get("id")
        if etype == "node" and eid is not None and "lat" in elem and "lon" in elem:
            node_coords[eid] = (float(elem["lat"]), float(elem["lon"]))
            if elem.get("tags"):
                tagged_nodes[eid] = elem
        elif etype == "way" and eid is not None and elem.get("nodes"):
            way_nodes[eid] = elem["nodes"]
            if elem.get("tags"):
                tagged_ways[eid] = elem
        elif etype == "relation" and eid is not None and elem.get("tags") and elem.get("members"):
            tagged_relations[eid] = elem

    def resolve_way_geom(nids: list[int]) -> list[dict[str, float]]:
        return [
            {"lat": node_coords[nid][0], "lon": node_coords[nid][1]}
            for nid in nids
            if nid in node_coords
        ]

    out_elements: list[dict[str, Any]] = list(tagged_nodes.values())
    for way in tagged_ways.values():
        geom = resolve_way_geom(way["nodes"])
        if not geom:
            continue
        c_lat, c_lon = _compute_geometry_centroid(geom)
        out_elements.append(
            {
                "type": "way",
                "id": way["id"],
                "tags": way["tags"],
                "geometry": geom,
                "center": {"lat": c_lat, "lon": c_lon},
            }
        )

    for rel in tagged_relations.values():
        resolved_members: list[dict[str, Any]] = []
        sample_pts: list[dict[str, float]] = []
        for member in rel.get("members", []):
            mtype = member.get("type")
            mref = member.get("ref")
            role = member.get("role", "outer")
            if mtype == "way" and mref in way_nodes:
                geom = resolve_way_geom(way_nodes[mref])
                if geom:
                    resolved_members.append(
                        {"type": "way", "ref": mref, "role": role, "geometry": geom}
                    )
                    if role != "inner":
                        sample_pts.extend(geom)
            elif mtype == "node" and mref in node_coords:
                lat, lon = node_coords[mref]
                sample_pts.append({"lat": lat, "lon": lon})
        if not resolved_members and not sample_pts:
            continue
        out_rel: dict[str, Any] = {
            "type": "relation",
            "id": rel["id"],
            "tags": rel["tags"],
            "members": resolved_members,
        }
        if sample_pts:
            c_lat, c_lon = _compute_geometry_centroid(sample_pts)
            out_rel["center"] = {"lat": c_lat, "lon": c_lon}
        out_elements.append(out_rel)

    return {"elements": out_elements}


def fetch_osm_map_api(
    bbox: BoundingBox,
    chunk_deg_lat: float = 0.014,
    chunk_deg_lon: float = 0.020,
    max_requests: int = 24,
    timeout: int = 30,
) -> dict[str, Any]:
    """Fetch OSM data directly from OpenStreetMap's official /api/0.6/map.json cgimap endpoint.

    Automatically splits the bounding box into small polite chunks (and subdivides any dense
    chunk that exceeds OSM's 50,000-node per-request cap) with transient retry + Retry-After.
    """
    lat_steps = max(1, math.ceil((bbox.north - bbox.south) / chunk_deg_lat))
    lon_steps = max(1, math.ceil((bbox.east - bbox.west) / chunk_deg_lon))
    d_lat = (bbox.north - bbox.south) / lat_steps
    d_lon = (bbox.east - bbox.west) / lon_steps

    queue: list[tuple[BoundingBox, int]] = []
    for i in range(lat_steps):
        for j in range(lon_steps):
            sub = BoundingBox(
                south=bbox.south + i * d_lat,
                west=bbox.west + j * d_lon,
                north=min(bbox.north, bbox.south + (i + 1) * d_lat),
                east=min(bbox.east, bbox.west + (j + 1) * d_lon),
            )
            queue.append((sub, 0))

    if len(queue) > max_requests:
        raise RuntimeError(
            f"Area is too large for OSM /api/0.6/map fallback ({len(queue)} chunks > {max_requests}). "
            "Reduce --radius-km or wait for Overpass mirrors."
        )

    print(f"  -> Fetching OSM data via official api.openstreetmap.org ({len(queue)} chunk(s))...")
    raw_elements: list[dict[str, Any]] = []
    requests_made = 0

    while queue:
        sub, depth = queue.pop(0)
        if requests_made >= max_requests:
            raise RuntimeError(
                f"Exceeded safety limit of {max_requests} OSM map API chunks; try a smaller --radius-km."
            )
        bbox_param = f"{sub.west:.6f},{sub.south:.6f},{sub.east:.6f},{sub.north:.6f}"
        url = f"{OSM_MAP_API_URL}?bbox={bbox_param}"
        req = urllib.request.Request(
            url,
            headers={"User-Agent": USER_AGENT, "Accept": "application/json"},
        )
        requests_made += 1
        subdivided = False
        last_err: Exception | None = None

        for attempt in range(3):
            try:
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                    raw_elements.extend(data.get("elements", []))
                    print(
                        f"     Chunk {requests_made} OK "
                        f"({len(data.get('elements', []))} elements, remaining={len(queue)})"
                    )
                    last_err = None
                    break
            except urllib.error.HTTPError as exc:
                if exc.code == 400 and depth < 3:
                    # Dense downtown chunk exceeded 50,000 nodes -> subdivide into 4 quadrants
                    mid_lat = (sub.south + sub.north) / 2.0
                    mid_lon = (sub.west + sub.east) / 2.0
                    print("     Chunk exceeded 50k nodes, subdividing into 4 smaller quadrants...")
                    queue = [
                        (BoundingBox(sub.south, sub.west, mid_lat, mid_lon), depth + 1),
                        (BoundingBox(sub.south, mid_lon, mid_lat, sub.east), depth + 1),
                        (BoundingBox(mid_lat, sub.west, sub.north, mid_lon), depth + 1),
                        (BoundingBox(mid_lat, mid_lon, sub.north, sub.east), depth + 1),
                    ] + queue
                    subdivided = True
                    last_err = None
                    break
                if exc.code in (429, 500, 502, 503, 504, 509) and attempt < 2:
                    retry_hdr = exc.headers.get("Retry-After") if exc.headers else None
                    try:
                        wait_s = min(30.0, float(retry_hdr)) if retry_hdr else float(2 ** (attempt + 1))
                    except ValueError:
                        wait_s = float(2 ** (attempt + 1))
                    print(f"     OSM API transient HTTP {exc.code}, retrying in {wait_s:.1f}s...")
                    time.sleep(wait_s)
                    last_err = exc
                    continue
                raise RuntimeError(f"OSM map API failed on {bbox_param}: HTTP {exc.code}") from exc
            except (urllib.error.URLError, TimeoutError) as exc:
                last_err = exc
                if attempt < 2:
                    wait_s = float(2 ** (attempt + 1))
                    print(f"     OSM API timeout/network error ({exc}), retrying in {wait_s:.1f}s...")
                    time.sleep(wait_s)
                    continue
                raise RuntimeError(f"OSM map API failed on {bbox_param}: {exc}") from exc

        if last_err is not None:
            raise RuntimeError(f"OSM map API failed on {bbox_param}: {last_err}") from last_err

        if not subdivided and queue:
            time.sleep(0.4)

    return convert_osm_api_elements(raw_elements)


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
    historic_sub = tags.get("historic")
    if historic_sub in ("yes", "building"):
        historic_sub = None
    subtype = historic_sub or tags.get("tourism") or tags.get("artwork_type")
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
    density: str = "all",
) -> list[PoiCandidate]:
    """Convert raw Overpass elements into validated PoiCandidate records."""
    candidates: list[PoiCandidate] = []
    seen_ids: set[str] = set()

    for elem in overpass_data.get("elements", []):
        tags: dict[str, str] = elem.get("tags") or {}
        if not matches_density(tags, density=density):
            continue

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

        lang_keys = list(SUPPORTED_NAME_LANGS)
        if preferred_lang and preferred_lang.lower() not in lang_keys:
            lang_keys.append(preferred_lang.lower())
        localized: list[tuple[str, str]] = []
        for lang in lang_keys:
            val = tags.get(f"name:{lang}")
            if val and val.strip():
                localized.append((lang, " ".join(val.split())))

        candidates.append(
            PoiCandidate(
                id=poi_id,
                name=" ".join(name.split()),
                category=category,
                lat=float(lat),
                lon=float(lon),
                hint=hint,
                score=score,
                localized_names=tuple(localized),
            )
        )

    return candidates


def deduplicate_pois(
    candidates: list[PoiCandidate],
    min_distance_m: float = 45.0,
    max_pois: int | None = None,
    name_dedup_distance_m: float = 150.0,
) -> list[PoiCandidate]:
    """Keep highest-scoring POIs while suppressing nearby overlapping or same-name markers."""
    ranked = sorted(candidates, key=lambda p: (-p.score, p.name.lower(), p.id))
    kept: list[PoiCandidate] = []
    kept_by_name: dict[str, list[PoiCandidate]] = {}

    for candidate in ranked:
        norm_name = candidate.name.lower()
        same_name_others = kept_by_name.get(norm_name)
        if same_name_others and any(
            haversine_m(candidate.lat, candidate.lon, other.lat, other.lon) < name_dedup_distance_m
            for other in same_name_others
        ):
            continue

        if min_distance_m > 0 and any(
            haversine_m(candidate.lat, candidate.lon, other.lat, other.lon) < min_distance_m
            for other in kept
        ):
            continue

        kept.append(candidate)
        kept_by_name.setdefault(norm_name, []).append(candidate)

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
        endpoints = [args.overpass_url] if args.overpass_url else None
        if args.source == "osm-api":
            raw_data = fetch_osm_map_api(resolved_bbox)
        else:
            query = build_overpass_query(resolved_bbox, density=args.density)
            print("Querying Overpass API...")
            try:
                raw_data = fetch_overpass(query, endpoints=endpoints)
            except RuntimeError as exc:
                if args.source == "overpass":
                    raise
                print(
                    f"Overpass mirrors unavailable ({exc}).\n"
                    "Falling back to official OpenStreetMap /api/0.6/map.json..."
                )
                raw_data = fetch_osm_map_api(resolved_bbox)

    candidates = extract_candidates(
        raw_data, preferred_lang=args.lang, density=args.density
    )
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
