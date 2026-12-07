import io
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from fastapi import FastAPI, HTTPException, UploadFile
from fastapi.testclient import TestClient
import numpy as np
from PIL import ExifTags, Image, TiffImagePlugin
import rasterio
from rasterio.transform import from_origin
from rasterio.warp import transform

from pest_detection import api


class PestTests(unittest.TestCase):
    def test_missing_weights(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, {
            "PEST_MODEL_PATH": str(Path(tmp) / "missing.pt"), "PEST_DEMO_MODE": "false"
        }):
            app = FastAPI()
            app.include_router(api.router)
            with TestClient(app) as client:
                status = client.get("/pest/model-status").json()
                self.assertFalse(status["ready"])
                self.assertIsNone(status["metrics"])
                self.assertIsNone(status["weightFileSizeMb"])
                self.assertEqual([item["id"] for item in status["classMapping"]], list(range(8)))
                missing = client.post("/pest/detect")
                self.assertEqual(missing.status_code, 503)
                self.assertEqual(missing.json()["detail"]["code"], "MODEL_NOT_CONFIGURED")
                demo = client.post("/pest/detect", data={"demo_sample": "grub"})
                self.assertEqual(demo.status_code, 200)
                self.assertTrue(demo.json()["simulated"])

    def test_all_eight_demo_boxes_match_the_synthetic_images(self):
        import base64
        self.assertEqual(len(api.model_status()["demoSamples"]), 8)
        for key, label in api.SAMPLES.items():
            with self.subTest(sample=key):
                result = api.detect(None, key, False)
                self.assertIs(result["simulated"], True)
                boxes = result["detections"]
                self.assertIn(len(boxes), (2, 3))
                self.assertEqual(len({box["confidence"] for box in boxes}), len(boxes))
                area = sum(box["areaRatio"] for box in boxes)
                if key in {"rust", "southern_blight"}:
                    self.assertGreaterEqual(area, .20)
                elif key in {"leaf_spot", "stem_rot", "spider_mite", "grub"}:
                    self.assertTrue(.05 <= area < .20)
                else:
                    self.assertLess(area, .05)
                with Image.open(io.BytesIO(base64.b64decode(result["imageBase64"]))) as image:
                    self.assertEqual(image.size, (640, 480))
                    for box in boxes:
                        self.assertEqual((box["name"], box["type"]), (label["name"], label["type"]))
                        x1, y1, x2, y2 = box["bbox"]
                        self.assertTrue(0 <= x1 < x2 <= image.width and 0 <= y1 < y2 <= image.height)
                        self.assertAlmostEqual(box["areaRatio"], (x2-x1)*(y2-y1)/(image.width*image.height))

    def test_model_status_reads_valid_metrics_and_ignores_invalid_cards(self):
        with TemporaryDirectory() as tmp:
            weights = Path(tmp) / "peanut_pest_v8.pt"
            weights.write_bytes(b"x" * 1048576)
            card = weights.with_suffix(".metrics.json")
            report = dict(modelArch="yolov8s", trainedAt="2026-12-04T10:00:00Z", imgsz=640, epochs=100,
                          mAP50=.82, mAP50_95=.68, precision=.84, recall=.80,
                          datasetSummary={"trainImages": 80, "valImages": 10},
                          perClass=[{"name": label["name"], "ap50": .81} for label in api.LABEL_MAP.values()])
            app = FastAPI()
            app.include_router(api.router)
            with patch.dict(os.environ, {"PEST_MODEL_PATH": str(weights)}), patch.object(api, "select_engine", return_value=(None, "pytorch")), TestClient(app) as client:
                card.write_text(json.dumps(report), encoding="utf-8")
                status = client.get("/pest/model-status").json()
                self.assertTrue(status["ready"])
                self.assertEqual(status["weightFileSizeMb"], 1)
                self.assertEqual(status["metrics"], report)
                report["perClass"].reverse()
                card.write_text(json.dumps(report), encoding="utf-8")
                self.assertIsNone(client.get("/pest/model-status").json()["metrics"])
                card.write_text("{broken", encoding="utf-8")
                self.assertIsNone(client.get("/pest/model-status").json()["metrics"])

    def test_upload_reads_exif_gps_or_returns_null(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, {
            "PEST_MODEL_PATH": str(Path(tmp) / "test.pt"), "PEST_DEMO_MODE": "false"
        }), patch.object(api, "infer", return_value={"detections": []}):
            Path(os.environ["PEST_MODEL_PATH"]).touch()
            exif = Image.Exif()
            rational = TiffImagePlugin.IFDRational
            exif[ExifTags.IFD.GPSInfo] = {1: "N", 2: tuple(map(rational, [36, 30, 0])),
                                          3: "W", 4: tuple(map(rational, [117, 15, 0]))}
            for metadata, expected in [(Image.Exif(), None), (exif, {"lat": 36.5, "lng": -117.25})]:
                with io.BytesIO() as buffer:
                    Image.new("RGB", (8, 8)).save(buffer, "JPEG", exif=metadata)
                    buffer.seek(0)
                    result = api.detect(UploadFile(buffer, filename="photo.jpg"), None, False)
                    self.assertEqual(result["exifGps"], expected)
                    self.assertFalse(result["simulated"])

    def test_multispectral_preview_and_projected_coordinates(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, {"PATROL_IMAGE_DIRECTORY": tmp}):
            root = Path(tmp)
            (root / "demo").mkdir()
            data = np.tile(np.arange(100, dtype=np.uint16), (80, 1))
            for name, crs in [("projected", "EPSG:3857"), ("no-crs", None)]:
                path = root / "demo" / f"{name}.tif"
                affine = from_origin(13_000_000, 4_500_000, 1, 1)
                with rasterio.open(path, "w", driver="GTiff", crs=crs, transform=affine,
                                   count=4, width=100, height=80, dtype=data.dtype) as dataset:
                    dataset.write(np.stack([data, data, data, data[::-1, ::-1]]))
                result = api.geotiff(api.GeoRequest(tif_path=f"demo/{name}.tif"))
                self.assertTrue(result["simulated"])
                item, = result["detections"]
                with Image.open(root / "pest/previews" / result["previewFile"]) as image:
                    self.assertEqual((image.mode, image.size), ("RGB", (100, 80)))
                    self.assertEqual(np.asarray(image).dtype, np.uint8)
                if crs:
                    lng, lat = transform(crs, "EPSG:4326", [13_000_050], [4_499_960])
                    self.assertAlmostEqual(item["geoLocation"]["lat"], lat[0])
                    self.assertAlmostEqual(item["geoLocation"]["lng"], lng[0])
                    self.assertGreater(item["areaMu"], 0)
                else:
                    self.assertIsNone(item["geoLocation"])
                    self.assertIsNone(item["areaMu"])
            with self.assertRaises(HTTPException) as invalid:
                api.geotiff(api.GeoRequest(tif_path="../outside.tif"))
            self.assertEqual(invalid.exception.status_code, 404)


if __name__ == "__main__":
    unittest.main()
