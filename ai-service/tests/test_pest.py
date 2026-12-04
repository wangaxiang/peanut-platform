import io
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
                self.assertFalse(client.get("/pest/model-status").json()["ready"])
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
                box, = result["detections"]
                self.assertEqual((box["name"], box["type"]), (label["name"], label["type"]))
                with Image.open(io.BytesIO(base64.b64decode(result["imageBase64"]))) as image:
                    x1, y1, x2, y2 = box["bbox"]
                    self.assertTrue(0 <= x1 < x2 <= image.width and 0 <= y1 < y2 <= image.height)
                    self.assertEqual(image.size, (result["width"], result["height"]))
                    self.assertAlmostEqual(box["areaRatio"], (x2-x1)*(y2-y1)/(image.width*image.height))

    def test_upload_reads_exif_gps_or_returns_null(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, {
            "PEST_MODEL_PATH": str(Path(tmp) / "test.pt"), "PEST_DEMO_MODE": "false"
        }), patch.object(api, "infer", return_value=[]):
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
