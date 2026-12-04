"""Unit tests for tools/fetch_pois.py."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import fetch_pois as fp


class TestGeoHelpers(unittest.TestCase):
    def test_parse_bbox_arg_valid(self) -> None:
        bbox = fp.parse_bbox_arg("47.34, 8.48, 47.41, 8.58")
        self.assertEqual(bbox, fp.BoundingBox(47.34, 8.48, 47.41, 8.58))
        self.assertEqual(bbox.to_overpass_str(), "47.340000,8.480000,47.410000,8.580000")

    def test_parse_bbox_arg_rejects_inverted_bounds(self) -> None:
        with self.assertRaises(ValueError):
            fp.parse_bbox_arg("48.0,8.4,47.0,8.6")

    def test_bbox_from_center(self) -> None:
        bbox = fp.bbox_from_center(50.0, 14.0, radius_km=2.0)
        self.assertLess(bbox.south, 50.0)
        self.assertGreater(bbox.north, 50.0)
        self.assertLess(bbox.west, 14.0)
        self.assertGreater(bbox.east, 14.0)

        north_dist = fp.haversine_m(50.0, 14.0, bbox.north, 14.0)
        east_dist = fp.haversine_m(50.0, 14.0, 50.0, bbox.east)
        self.assertAlmostEqual(north_dist, 2000.0, delta=30.0)
        self.assertAlmostEqual(east_dist, 2000.0, delta=30.0)

    def test_haversine_known_distance(self) -> None:
        # ~1.11 km for 0.01 deg latitude near equator
        dist = fp.haversine_m(0.0, 0.0, 0.01, 0.0)
        self.assertAlmostEqual(dist, 1111.9, delta=5.0)


class TestOverpassQueryAndParsing(unittest.TestCase):
    def test_build_overpass_query_densities(self) -> None:
        bbox = fp.BoundingBox(47.34, 8.48, 47.41, 8.58)
        query = fp.build_overpass_query(bbox, density="curated")
        self.assertIn('node["tourism"]', query)
        self.assertIn('way["historic"]', query)
        self.assertIn('relation["tourism"]', query)
        self.assertIn('relation["historic"]', query)
        self.assertIn('out center tags;', query)
        self.assertNotIn("~", query)

        # Verify local density filtering excludes non-sightseeing tourism (e.g. hotels)
        self.assertFalse(fp.matches_density({"tourism": "hotel", "wikidata": "Q1"}, "all"))
        self.assertFalse(fp.matches_density({"tourism": "artwork"}, "curated"))
        self.assertTrue(fp.matches_density({"tourism": "artwork", "wikidata": "Q1"}, "curated"))
        self.assertTrue(fp.matches_density({"tourism": "viewpoint"}, "balanced"))
        self.assertFalse(fp.matches_density({"tourism": "artwork"}, "balanced"))
        self.assertTrue(fp.matches_density({"tourism": "artwork"}, "all"))

    def test_extract_candidates_handles_nodes_ways_and_lang(self) -> None:
        sample = {
            "elements": [
                {
                    "type": "node",
                    "id": 101,
                    "lat": 52.516275,
                    "lon": 13.377704,
                    "tags": {
                        "name": "Brandenburger Tor",
                        "name:en": "Brandenburg Gate",
                        "historic": "monument",
                        "start_date": "1791",
                        "wikidata": "Q82425",
                        "wikipedia": "en:Brandenburg Gate",
                    },
                },
                {
                    "type": "way",
                    "id": 202,
                    "center": {"lat": 50.0909, "lon": 14.4005},
                    "tags": {
                        "name": "Prague Castle",
                        "historic": "castle",
                        "description": "Ancient seat of Bohemian kings overlooking the Vltava.",
                    },
                },
                {
                    # Missing name -> should be skipped
                    "type": "node",
                    "id": 303,
                    "lat": 50.0,
                    "lon": 14.0,
                    "tags": {"tourism": "artwork"},
                },
                {
                    # Missing coordinates -> should be skipped
                    "type": "relation",
                    "id": 404,
                    "tags": {"name": "Broken Relation", "historic": "ruins"},
                },
            ]
        }

        pois = fp.extract_candidates(sample, preferred_lang="en")
        self.assertEqual(len(pois), 2)

        by_id = {p.id: p for p in pois}
        gate = by_id["osm_node_101"]
        self.assertEqual(gate.name, "Brandenburg Gate")
        self.assertEqual(gate.category, "monument")
        self.assertEqual(gate.hint, "Monument (1791)")

        castle = by_id["osm_way_202"]
        self.assertEqual(castle.category, "castle")
        self.assertIn("Bohemian kings", castle.hint)

    def test_deduplication_prefers_higher_score_and_enforces_spacing(self) -> None:
        high_score = fp.PoiCandidate(
            id="osm_way_1",
            name="Grossmünster",
            category="monument",
            lat=47.37010,
            lon=8.54410,
            hint="Romanesque church",
            score=95,
        )
        # 15 meters away, lower score -> should be suppressed
        nearby_low = fp.PoiCandidate(
            id="osm_node_2",
            name="Grossmünster Plaque",
            category="artwork",
            lat=47.37020,
            lon=8.54415,
            hint="Plaque",
            score=20,
        )
        # Same name ~90 m away (< 150 m name-dedup threshold) -> duplicate suppressed
        same_name_nearby = fp.PoiCandidate(
            id="osm_node_3",
            name="grossmünster",
            category="attraction",
            lat=47.37090,
            lon=8.54410,
            hint="Duplicate",
            score=30,
        )
        # Same generic name ~700 m away (> 150 m) -> distinct landmark kept!
        same_name_far = fp.PoiCandidate(
            id="osm_node_5",
            name="grossmünster",
            category="monument",
            lat=47.37650,
            lon=8.54900,
            hint="Distinct landmark across town",
            score=40,
        )
        # Farther away -> kept
        distinct = fp.PoiCandidate(
            id="osm_node_4",
            name="Lindenhof",
            category="viewpoint",
            lat=47.37290,
            lon=8.54080,
            hint="Hilltop viewpoint",
            score=80,
        )

        kept = fp.deduplicate_pois(
            [nearby_low, same_name_nearby, same_name_far, distinct, high_score],
            min_distance_m=45.0,
        )
        self.assertEqual([p.id for p in kept], ["osm_node_5", "osm_way_1", "osm_node_4"])

        capped = fp.deduplicate_pois(
            [nearby_low, distinct, high_score],
            min_distance_m=45.0,
            max_pois=1,
        )
        self.assertEqual([p.id for p in capped], ["osm_way_1"])

    def test_cli_end_to_end_with_raw_input(self) -> None:
        raw_overpass = {
            "elements": [
                {
                    "type": "node",
                    "id": 999,
                    "lat": 47.3729,
                    "lon": 8.5408,
                    "tags": {
                        "name": "Lindenhof",
                        "tourism": "viewpoint",
                        "wikidata": "Q671234",
                    },
                }
            ]
        }

        with tempfile.TemporaryDirectory() as tmpdir:
            raw_path = Path(tmpdir) / "raw.json"
            out_path = Path(tmpdir) / "pois.json"
            raw_path.write_text(json.dumps(raw_overpass), encoding="utf-8")

            rc = fp.main(["--raw-input", str(raw_path), "-o", str(out_path)])
            self.assertEqual(rc, 0)

            output = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(len(output), 1)
            self.assertEqual(
                output[0],
                {
                    "id": "osm_node_999",
                    "name": "Lindenhof",
                    "category": "viewpoint",
                    "lat": 47.3729,
                    "lon": 8.5408,
                    "hint": "Viewpoint",
                },
            )

    def test_exports_multilingual_names_map(self) -> None:
        raw = {
            "elements": [
                {
                    "type": "way",
                    "id": 42,
                    "center": {"lat": 46.9472, "lon": 7.4514},
                    "tags": {
                        "name": "Berner Münster",
                        "name:en": "Bern Minster",
                        "name:fr": "Collégiale de Berne",
                        "name:de": "Berner Münster",
                        "historic": "monument",
                    },
                }
            ]
        }
        candidates = fp.extract_candidates(raw)
        self.assertEqual(len(candidates), 1)
        payload = candidates[0].to_dict()
        self.assertEqual(
            payload["names"],
            {
                "en": "Bern Minster",
                "de": "Berner Münster",
                "fr": "Collégiale de Berne",
            },
        )


if __name__ == "__main__":
    unittest.main()
