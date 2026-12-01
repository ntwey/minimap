"""Unit tests for tools/build_walk_graph.py."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import build_walk_graph as bwg


class TestWalkGraphBuilder(unittest.TestCase):
    def test_is_walkable_way_filters_motorways_and_private_paths(self) -> None:
        self.assertTrue(bwg.is_walkable_way({"highway": "pedestrian"}))
        self.assertTrue(bwg.is_walkable_way({"highway": "footway"}))
        self.assertTrue(bwg.is_walkable_way({"highway": "residential"}))
        self.assertFalse(bwg.is_walkable_way({"highway": "motorway"}))
        self.assertFalse(bwg.is_walkable_way({"highway": "residential", "foot": "no"}))
        self.assertFalse(bwg.is_walkable_way({"highway": "footway", "access": "private"}))
        self.assertTrue(
            bwg.is_walkable_way({"highway": "footway", "access": "private", "foot": "permissive"})
        )

    def test_builds_connected_graph_preserving_intersections(self) -> None:
        osm = {
            "elements": [
                {
                    "type": "way",
                    "id": 1,
                    "tags": {"highway": "pedestrian", "name": "Kramgasse"},
                    "geometry": [
                        {"lat": 46.94800, "lon": 7.44700},
                        {"lat": 46.94800, "lon": 7.44800},
                        {"lat": 46.94800, "lon": 7.44900},
                    ],
                },
                {
                    "type": "way",
                    "id": 2,
                    "tags": {"highway": "footway", "name": "Side Alley"},
                    "geometry": [
                        {"lat": 46.94800, "lon": 7.44800},
                        {"lat": 46.94880, "lon": 7.44800},
                    ],
                },
                {
                    # Motorway must be excluded
                    "type": "way",
                    "id": 3,
                    "tags": {"highway": "motorway"},
                    "geometry": [
                        {"lat": 46.95000, "lon": 7.44000},
                        {"lat": 46.95000, "lon": 7.46000},
                    ],
                },
            ]
        }

        graph = bwg.build_walk_graph_from_osm(osm, min_segment_m=10.0)
        # 4 distinct vertices: west, junction, east, north
        self.assertEqual(len(graph["nodes"]), 4)
        # 3 undirected edges meeting at the shared junction
        self.assertEqual(len(graph["edges"]), 3)
        for u, v, dist_m in graph["edges"]:
            self.assertNotEqual(u, v)
            self.assertGreater(dist_m, 50)

        with tempfile.TemporaryDirectory() as tmpdir:
            raw_path = Path(tmpdir) / "osm.json"
            out_path = Path(tmpdir) / "bern_walk_graph.json"
            raw_path.write_text(json.dumps(osm), encoding="utf-8")
            rc = bwg.main(["--raw-osm", str(raw_path), "-o", str(out_path)])
            self.assertEqual(rc, 0)
            loaded = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(len(loaded["nodes"]), 4)
            self.assertEqual(len(loaded["edges"]), 3)


if __name__ == "__main__":
    unittest.main()
