"""Unit tests for tools/pack_city.py and updated coordinate helpers in fetch_pois.py."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import build_mbtiles as bm
import fetch_pois as fp
import pack_city as pc


class TestPackCity(unittest.TestCase):
    def test_slugify_name(self) -> None:
        self.assertEqual(pc.slugify_name("Bern"), "bern")
        self.assertEqual(pc.slugify_name("Zürich, Switzerland"), "zurich")
        self.assertEqual(pc.slugify_name("St. Gallen"), "st_gallen")

    def test_bbox_for_pois_adds_padding(self) -> None:
        pois = [
            fp.PoiCandidate("osm_1", "Zytglogge", "monument", 46.9480, 7.4478, "Clock tower", 80),
            fp.PoiCandidate("osm_2", "BärenPark", "attraction", 46.9486, 7.4601, "Bear park", 70),
        ]
        bbox = fp.bbox_for_pois(pois, padding_m=300.0)
        self.assertIsNotNone(bbox)
        assert bbox is not None
        self.assertLess(bbox.south, 46.9480)
        self.assertGreater(bbox.north, 46.9486)
        self.assertLess(bbox.west, 7.4478)
        self.assertGreater(bbox.east, 7.4601)

    def test_convert_osm_api_elements_reconstructs_ways_and_centers(self) -> None:
        raw = [
            {"type": "node", "id": 1, "lat": 46.9480, "lon": 7.4470, "tags": {"name": "Zytglogge", "historic": "tower"}},
            {"type": "node", "id": 2, "lat": 46.9490, "lon": 7.4490},
            {"type": "way", "id": 10, "nodes": [1, 2], "tags": {"highway": "primary", "name": "Kramgasse"}},
        ]
        converted = fp.convert_osm_api_elements(raw)
        elems = converted["elements"]
        self.assertEqual(len(elems), 2)
        way = next(e for e in elems if e["type"] == "way")
        self.assertEqual(len(way["geometry"]), 2)
        self.assertAlmostEqual(way["center"]["lat"], 46.9485)
        self.assertAlmostEqual(way["center"]["lon"], 7.4480)

    def test_end_to_end_pack_city_offline_bern(self) -> None:
        raw_pois = {
            "elements": [
                {
                    "type": "node",
                    "id": 1001,
                    "lat": 46.9480,
                    "lon": 7.4478,
                    "tags": {
                        "name": "Zytglogge",
                        "historic": "tower",
                        "wikidata": "Q672629",
                    },
                },
                {
                    "type": "node",
                    "id": 1002,
                    "lat": 46.9486,
                    "lon": 7.4601,
                    "tags": {
                        "name": "BärenPark",
                        "tourism": "attraction",
                        "wikidata": "Q809826",
                    },
                },
            ]
        }
        raw_map = {
            "elements": [
                {
                    "type": "way",
                    "id": 2001,
                    "tags": {"waterway": "river"},
                    "geometry": [
                        {"lat": 46.9460, "lon": 7.4450},
                        {"lat": 46.9500, "lon": 7.4610},
                    ],
                },
                {
                    "type": "way",
                    "id": 2002,
                    "tags": {"highway": "primary"},
                    "geometry": [
                        {"lat": 46.9478, "lon": 7.4420},
                        {"lat": 46.9484, "lon": 7.4605},
                    ],
                },
            ]
        }

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            pois_fixture = tmp / "pois_raw.json"
            map_fixture = tmp / "map_raw.json"
            out_dir = tmp / "city_packs"
            pois_fixture.write_text(json.dumps(raw_pois), encoding="utf-8")
            map_fixture.write_text(json.dumps(raw_map), encoding="utf-8")

            rc = pc.main(
                [
                    "--center",
                    "46.9480,7.4474",
                    "--radius-km",
                    "0.8",
                    "--name",
                    "Bern",
                    "--zooms",
                    "15",
                    "--scale",
                    "1",
                    "--out-dir",
                    str(out_dir),
                    "--raw-pois-osm",
                    str(pois_fixture),
                    "--raw-map-osm",
                    str(map_fixture),
                ]
            )
            self.assertEqual(rc, 0)

            pois_out = out_dir / "bern_pois.json"
            mbtiles_out = out_dir / "bern.mbtiles"
            graph_out = out_dir / "bern_walk_graph.json"
            self.assertTrue(pois_out.exists())
            self.assertTrue(mbtiles_out.exists())
            self.assertTrue(graph_out.exists())

            graph_data = json.loads(graph_out.read_text(encoding="utf-8"))
            self.assertGreaterEqual(len(graph_data["nodes"]), 2)
            self.assertGreaterEqual(len(graph_data["edges"]), 1)

            pois_data = json.loads(pois_out.read_text(encoding="utf-8"))
            self.assertEqual(len(pois_data), 2)
            self.assertEqual({p["name"] for p in pois_data}, {"Zytglogge", "BärenPark"})

            info = bm.inspect_mbtiles(mbtiles_out)
            self.assertGreater(info["total_tiles"], 0)
            self.assertEqual(info["metadata"]["name"], "bern")
            self.assertEqual(info["metadata"]["format"], "webp")


if __name__ == "__main__":
    unittest.main()
