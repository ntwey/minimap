"""Unit tests for tools/build_mbtiles.py."""

from __future__ import annotations

import io
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

import build_mbtiles as bm
from fetch_pois import BoundingBox


class TestTileMath(unittest.TestCase):
    def test_xyz_tms_roundtrip(self) -> None:
        # At zoom 16, 2^16 = 65536
        tms = bm.xyz_to_tms(16, 22938)
        self.assertEqual(tms, 65535 - 22938)
        self.assertEqual(bm.tms_to_xyz(16, tms), 22938)

    def test_latlon_to_tile_known_zurich(self) -> None:
        # Zurich center (47.3769, 8.5417) at zoom 14 -> (8580, 5737)
        x, y = bm.latlon_to_tile(47.3769, 8.5417, 14)
        self.assertEqual((x, y), (8580, 5737))
        # Verify Zurich center lies inside the returned tile's NW..SE bounds
        nw_lat, nw_lon = bm.tile_to_latlon(x, y, 14)
        se_lat, se_lon = bm.tile_to_latlon(x + 1, y + 1, 14)
        self.assertLessEqual(se_lat, 47.3769)
        self.assertLessEqual(47.3769, nw_lat)
        self.assertLessEqual(nw_lon, 8.5417)
        self.assertLessEqual(8.5417, se_lon)

    def test_parse_zooms_arg(self) -> None:
        self.assertEqual(bm.parse_zooms_arg("13-16"), [13, 14, 15, 16])
        self.assertEqual(bm.parse_zooms_arg("13, 15-17"), [13, 15, 16, 17])
        with self.assertRaises(ValueError):
            bm.parse_zooms_arg("17-13")
        with self.assertRaises(ValueError):
            bm.parse_zooms_arg("25")

    def test_validate_tile_url_blocks_public_osm(self) -> None:
        with self.assertRaises(ValueError):
            bm.validate_tile_url_template("https://tile.openstreetmap.org/{z}/{x}/{y}.png")
        with self.assertRaises(ValueError):
            bm.validate_tile_url_template("http://localhost:8080/{z}/{x}.png")
        # Localhost or custom server passes
        bm.validate_tile_url_template("http://localhost:8080/styles/dark/{z}/{x}/{y}.png")


class TestMBTilesStorageAndPack(unittest.TestCase):
    def test_mbtiles_writer_stores_tms_row_and_metadata(self) -> None:
        bbox = BoundingBox(47.36, 8.52, 47.39, 8.56)
        with tempfile.TemporaryDirectory() as tmpdir:
            out = Path(tmpdir) / "test.mbtiles"
            with bm.MBTilesWriter(out) as writer:
                writer.set_metadata(bm.standard_metadata("zurich", "png", bbox, [15, 16]))
                writer.put_xyz_tile(15, 17160, 11472, b"\x89PNGfake")
                self.assertTrue(writer.has_xyz_tile(15, 17160, 11472))
                self.assertFalse(writer.has_xyz_tile(15, 17160, 11473))

            # Verify raw SQLite stores TMS flipped Y
            conn = sqlite3.connect(str(out))
            row = conn.execute(
                "SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles"
            ).fetchone()
            conn.close()
            self.assertEqual(row[0], 15)
            self.assertEqual(row[1], 17160)
            self.assertEqual(row[2], bm.xyz_to_tms(15, 11472))
            self.assertEqual(row[3], b"\x89PNGfake")

            info = bm.inspect_mbtiles(out)
            self.assertEqual(info["total_tiles"], 1)
            self.assertEqual(info["metadata"]["format"], "png")
            self.assertEqual(info["metadata"]["minzoom"], "15")

    def test_pack_tiles_directory(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            root = Path(tmpdir) / "tiles"
            tile_path = root / "15" / "17160" / "11472.png"
            tile_path.parent.mkdir(parents=True, exist_ok=True)
            tile_path.write_bytes(b"PNG_DATA")

            out = Path(tmpdir) / "packed.mbtiles"
            count, zooms = bm.pack_tiles_directory(root, out, name="zurich")
            self.assertEqual(count, 1)
            self.assertEqual(zooms, [15])

            info = bm.inspect_mbtiles(out)
            self.assertEqual(info["total_tiles"], 1)
            self.assertEqual(info["metadata"]["name"], "zurich")
            self.assertEqual(info["zooms"][0]["tms_y_range"], (bm.xyz_to_tms(15, 11472), bm.xyz_to_tms(15, 11472)))


class TestDarkOledRenderer(unittest.TestCase):
    def test_end_to_end_render_from_raw_osm(self) -> None:
        from PIL import Image

        # Synthetic Zurich-center features: a park polygon, river, primary & residential roads
        sample_osm = {
            "elements": [
                {
                    "type": "way",
                    "id": 1,
                    "tags": {"leisure": "park"},
                    "geometry": [
                        {"lat": 47.3760, "lon": 8.5400},
                        {"lat": 47.3760, "lon": 8.5430},
                        {"lat": 47.3780, "lon": 8.5430},
                        {"lat": 47.3780, "lon": 8.5400},
                        {"lat": 47.3760, "lon": 8.5400},
                    ],
                },
                {
                    "type": "way",
                    "id": 2,
                    "tags": {"waterway": "river"},
                    "geometry": [
                        {"lat": 47.3740, "lon": 8.5410},
                        {"lat": 47.3800, "lon": 8.5425},
                    ],
                },
                {
                    "type": "way",
                    "id": 3,
                    "tags": {"highway": "primary"},
                    "geometry": [
                        {"lat": 47.3750, "lon": 8.5380},
                        {"lat": 47.3790, "lon": 8.5460},
                    ],
                },
                {
                    "type": "way",
                    "id": 4,
                    "tags": {"highway": "residential"},
                    "geometry": [
                        {"lat": 47.3785, "lon": 8.5390},
                        {"lat": 47.3755, "lon": 8.5450},
                    ],
                },
            ]
        }

        with tempfile.TemporaryDirectory() as tmpdir:
            raw_path = Path(tmpdir) / "osm.json"
            out_png = Path(tmpdir) / "zurich.mbtiles"
            out_webp = Path(tmpdir) / "zurich_webp.mbtiles"
            raw_path.write_text(json.dumps(sample_osm), encoding="utf-8")

            rc = bm.main(
                [
                    "render",
                    "--bbox",
                    "47.375,8.539,47.379,8.545",
                    "--raw-osm",
                    str(raw_path),
                    "--zooms",
                    "15-16",
                    "--scale",
                    "2",
                    "-o",
                    str(out_png),
                ]
            )
            self.assertEqual(rc, 0)

            info = bm.inspect_mbtiles(out_png)
            self.assertGreater(info["total_tiles"], 0)
            self.assertEqual(info["metadata"]["format"], "png")

            # Decode a tile from zoom 16 and verify dimensions + rendered pixels
            conn = sqlite3.connect(str(out_png))
            blobs = [
                r[0]
                for r in conn.execute(
                    "SELECT tile_data FROM tiles WHERE zoom_level=16"
                ).fetchall()
            ]
            conn.close()
            self.assertGreater(len(blobs), 0)

            saw_non_bg = False
            for blob in blobs:
                img = Image.open(io.BytesIO(blob)).convert("RGB")
                self.assertEqual(img.size, (256, 256))
                # Check that at least one tile has rendered road/park/water colors
                colors = img.getcolors(maxcolors=256)
                if colors is None or len(colors) > 1:
                    saw_non_bg = True
            self.assertTrue(saw_non_bg, "Expected rendered features on at least one Z16 tile")

            # Also verify WebP output works
            rc_webp = bm.main(
                [
                    "render",
                    "--bbox",
                    "47.375,8.539,47.379,8.545",
                    "--raw-osm",
                    str(raw_path),
                    "--zooms",
                    "15",
                    "--format",
                    "webp",
                    "--scale",
                    "1",
                    "-o",
                    str(out_webp),
                ]
            )
            self.assertEqual(rc_webp, 0)
            self.assertEqual(bm.inspect_mbtiles(out_webp)["metadata"]["format"], "webp")

    def test_stitches_multipolygon_relation_water_rings(self) -> None:
        # Two open outer ways that together form a closed river polygon (e.g. Aare riverbank)
        raw_osm_api = [
            {"type": "node", "id": 1, "lat": 46.9470, "lon": 7.4450},
            {"type": "node", "id": 2, "lat": 46.9470, "lon": 7.4500},
            {"type": "node", "id": 3, "lat": 46.9490, "lon": 7.4500},
            {"type": "node", "id": 4, "lat": 46.9490, "lon": 7.4450},
            {"type": "way", "id": 10, "nodes": [1, 2, 3]},
            {"type": "way", "id": 11, "nodes": [3, 4, 1]},
            {
                "type": "relation",
                "id": 99,
                "tags": {"type": "multipolygon", "natural": "water", "name": "Aare"},
                "members": [
                    {"type": "way", "ref": 10, "role": "outer"},
                    {"type": "way", "ref": 11, "role": "outer"},
                ],
            },
        ]
        import fetch_pois as fp

        converted = fp.convert_osm_api_elements(raw_osm_api)
        features = bm.parse_osm_geometry(converted)
        water_polys = [f for f in features if f.layer == "water_poly" and f.is_polygon]
        self.assertEqual(len(water_polys), 1)
        self.assertGreaterEqual(len(water_polys[0].points), 5)


if __name__ == "__main__":
    unittest.main()
