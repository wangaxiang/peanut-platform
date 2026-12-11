import copy
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from fastapi import FastAPI
from fastapi.testclient import TestClient
import geopandas as gpd
import numpy as np
from pyproj import Transformer
import rasterio
from rasterio.transform import from_origin
from shapely.geometry import Point, box, mapping, shape
from shapely.ops import transform, unary_union

from pest_detection.catalog import SAMPLES
from prescription.agronomy_rules import BASELINE_NOTE, CHEMICALS
from prescription.api import router
from prescription.generator import SQM_PER_MU


class PrescriptionTests(unittest.TestCase):
    def setUp(self):
        app = FastAPI()
        app.include_router(router)
        self.client = TestClient(app)
        self.addCleanup(self.client.close)
        self.utm = "EPSG:32650"
        self.to_wgs = Transformer.from_crs(self.utm, "EPSG:4326", always_xy=True).transform
        self.to_utm = Transformer.from_crs("EPSG:4326", self.utm, always_xy=True).transform
        self.x, self.y = 495000, 3840000
        self.field = box(self.x, self.y, self.x + 150, self.y + 90)
        self.config = dict(map_type="fertilize", growth_stage="花针期")
        self.payload = dict(**self.config, field_geojson=mapping(transform(self.to_wgs, self.field)))

    def post(self, route, payload):
        response = self.client.post(f"/prescription/{route}", json=payload)
        self.assertEqual(response.status_code, 200, response.text)
        return response

    def generate(self, **changes):
        return self.post("generate", self.payload | changes).json()

    def point(self, x, y):
        lng, lat = self.to_wgs(self.x + x, self.y + y)
        return dict(lng=lng, lat=lat)

    def ndvi(self, root, value, raster_crs="EPSG:32649"):
        field = transform(Transformer.from_crs(self.utm, raster_crs, always_xy=True).transform, self.field)
        left, bottom, right, top = field.bounds
        width, height = int(right - left) + 8, int(top - bottom) + 8
        data = np.full((height, width), value, dtype=np.float32)
        data[::4, ::4] = -9999
        data[1::4, 1::4] = np.nan
        data[2::4, 2::4] = -32768
        with rasterio.open(Path(root) / "ndvi.tif", "w", driver="GTiff", width=width, height=height,
                           count=1, dtype="float32", crs=raster_crs, nodata=-32768,
                           transform=from_origin(left - 3, top + 3, 1, 1)) as dataset:
            dataset.write(data, 1)

    def test_cross_crs_sampling_and_exterior_boundary(self):
        # A notch creates partial cells, a tiny detached fragment must disappear.
        field = self.field.difference(box(self.x + 132, self.y + 67, self.x + 151, self.y + 91))
        field = unary_union([field, box(self.x + 151, self.y + 2, self.x + 152, self.y + 3)])
        with TemporaryDirectory() as root, patch.dict("os.environ", PATROL_IMAGE_DIRECTORY=root):
            self.ndvi(root, 0.83)
            result = self.generate(ndvi_path="ndvi.tif", field_geojson=mapping(transform(self.to_wgs, field)))
            missing = self.generate(ndvi_path="not-found.tif")
            self.assertIsNone(missing["zones"]["features"][0]["properties"]["ndvi_mean"])
            for path in ("../ndvi.tif", r"..\ndvi.tif", r"C:\ndvi.tif"):
                with self.subTest(path=path):
                    response = self.client.post("/prescription/generate", json=self.payload | {"ndvi_path": path})
                    self.assertEqual(response.status_code, 422)
        cells = result["zones"]["features"]
        self.assertAlmostEqual(sum(f["properties"]["area_mu"] for f in cells), (field.area - 1) / SQM_PER_MU)
        self.assertTrue(any(not f["properties"]["is_boundary"] for f in cells))
        self.assertTrue(any(f["properties"]["area_mu"] < 224 / SQM_PER_MU for f in cells))
        for i, feature in enumerate(cells, 1):
            props = feature["properties"]
            cell = transform(self.to_utm, shape(feature["geometry"]))
            self.assertLess(cell.difference(field).area, 1e-6)
            self.assertEqual(props["zone_id"], i)
            self.assertEqual(props["is_boundary"], cell.distance(field.boundary) < 1e-6)
            self.assertAlmostEqual(props["ndvi_mean"], 0.83, places=6)

    def test_soil_sources_zero_one_and_three_collinear_points(self):
        points = [dict(**self.point(x, 7.5), soil_n_mg_kg=n, soil_p_mg_kg=20, soil_k_mg_kg=110)
                  for x, n in ((7.5, 30), (67.5, 75), (142.5, 120))]
        for count, source in ((0, "soil_type_baseline"), (1, "sensor_single"), (3, "sensor_idw")):
            with self.subTest(count=count):
                result = self.generate(soil_points=points[:count] + [self.point(15, 15)], soil_type="沙壤土")
                rows = [f["properties"] for f in result["zones"]["features"]]
                self.assertEqual({row["soil_source"] for row in rows}, {source})
                self.assertEqual(BASELINE_NOTE in result["summary"]["dataQualityNotes"], count == 0)
                self.assertAlmostEqual(rows[0]["soil_n_mg_kg"], 65 if count == 0 else 30)
                if count == 3:
                    weights = [distance ** -2 for distance in (15, 45, 120)]
                    self.assertAlmostEqual(rows[1]["soil_n_mg_kg"], np.average((30, 75, 120), weights=weights))
                    self.assertAlmostEqual(rows[9]["soil_n_mg_kg"], 120)
                else:
                    self.assertEqual(len({row["soil_n_mg_kg"] for row in rows}), 1)

    def test_pegging_calcium_and_vigorous_crop_nitrogen_cutoff(self):
        normal = self.generate()
        self.assertGreater(normal["zones"]["features"][0]["properties"]["amount_n"], 0)
        with TemporaryDirectory() as root, patch.dict("os.environ", PATROL_IMAGE_DIRECTORY=root):
            self.ndvi(root, 0.78)
            vigorous = self.generate(ndvi_path="ndvi.tif")
        for feature in vigorous["zones"]["features"]:
            props = feature["properties"]
            self.assertEqual(props["amount_n"], 0)
            self.assertGreaterEqual(props["amount_ca"], 10)
            self.assertLessEqual(props["amount_ca"], 25)
            self.assertIn("长势偏旺，已自动停氮", props["advisory"])
        summary = vigorous["summary"]
        self.assertEqual(summary["total_n_kg"], 0)
        self.assertAlmostEqual(summary["commercial_fertilizers"][-1]["total_kg"],
                               summary["total_cao_kg"] / 0.22, places=2)
        self.assertGreater(summary["saving_pct"], 0)

    def spray_payload(self):
        return dict(map_type="spray", target_pest_code="leaf_spot", growth_stage="花针期",
                    pest_hotspots=[self.point(7.5, 7.5)])

    def test_hotspot_distance_levels_and_water_tanks(self):
        result = self.generate(**self.spray_payload(), applicator_mode="boom_sprayer")
        self.assertEqual(set(CHEMICALS), set(SAMPLES))
        self.assertEqual(result["sourceMode"], "pest_hotspot")
        rows = [f["properties"] for f in result["zones"]["features"]]
        self.assertEqual([row["rate_level"] for row in rows[:5]], ["high", "high", "medium", "medium", "low"])
        self.assertAlmostEqual(rows[2]["hotspot_distance_m"], 22.5)
        for row, ratio in zip(rows[:5], (1.15, 1.15, 0.85, 0.85, 0.4)):
            self.assertAlmostEqual(row["dose_per_mu"], 65 * ratio)
        self.assertIn("安全间隔期", result["recommendedChemical"]["compliance"])
        self.assertTrue(result["rotationAlternatives"])
        summary = result["summary"]
        self.assertAlmostEqual(summary["total_water_l"], self.field.area / SQM_PER_MU * 30, places=3)
        self.assertEqual(summary["tank_count"], 3)
        self.assertAlmostEqual(summary["dose_per_tank"], summary["total_dose"] / 3, places=3)
        self.assertAlmostEqual(summary["saving_pct"], (1 - summary["total_dose"] / summary["uniform_dose"]) * 100, places=2)
        self.assertGreater(summary["estimated_saving_yuan"], 0)

    def test_spray_stress_and_uniform_fallback(self):
        config = self.spray_payload() | {"pest_hotspots": []}
        result = self.generate(**config)
        self.assertEqual(result["summary"]["saving_pct"], 0)
        self.assertEqual(result["summary"]["tank_count"], 2)
        self.assertTrue(any("无病虫害热点" in note for note in result["summary"]["dataQualityNotes"]))
        with TemporaryDirectory() as root, patch.dict("os.environ", PATROL_IMAGE_DIRECTORY=root):
            for ndvi, level in ((0.3, "medium"), (0.7, "skip")):
                self.ndvi(root, ndvi)
                spatial = self.generate(**config, ndvi_path="ndvi.tif")
                self.assertEqual({f["properties"]["rate_level"] for f in spatial["zones"]["features"]}, {level})

    def test_harvest_wind_rain_and_heat_guardrails(self):
        settings = self.spray_payload() | dict(growth_stage="收获期", days_to_harvest=13,
                                                weather=dict(wind_speed_m_s=4.1, rain_probability_pct=60,
                                                             temperature_c=33))
        result = self.generate(**settings)
        self.assertEqual({r["code"]: r["level"] for r in result["guardrails"]},
                         dict(harvest_stage="block", harvest_near="block", wind="block", rain="block",
                              heat="warn", pesticide_label="warn"))
        self.assertEqual(result["summary"]["total_dose"], 0)
        self.assertEqual(self.generate(growth_stage="已收获")["summary"]["total_cao_kg"], 0)
        rain = self.generate(weather={"is_raining": True})["guardrails"]
        self.assertTrue(any(r["code"] == "rain" and r["level"] == "block" for r in rain))

    def test_freeze_low_temperature_and_48h_precipitation_guardrails(self):
        for mode in (self.config, self.spray_payload()):
            for temperature, code, level in ((-1.4, "freeze", "block"), (0, "freeze", "block"),
                                             (0.1, "low_temp", "warn"), (11.9, "low_temp", "warn")):
                with self.subTest(map_type=mode["map_type"], temperature=temperature):
                    result = self.generate(**(mode | {"weather": {
                        "temperature_c": temperature, "rain_probability_pct": 25,
                        "forecast_max_rain_prob_48h_pct": 75,
                    }}))
                    rules = {item["code"]: item["level"] for item in result["guardrails"]}
                    self.assertEqual(rules.get(code), level)
                    self.assertEqual(rules.get("rain_forecast_48h"), "warn")
                    self.assertNotIn("rain", rules)
                    self.assertNotIn("no_threshold_exceeded", rules)
        weather = {"temperature_c": 12, "rain_probability_pct": 60, "forecast_max_rain_prob_48h_pct": 75}
        rules = {item["code"]: item["level"] for item in self.generate(weather=weather)["guardrails"]}
        self.assertEqual(rules.get("rain"), "block")
        self.assertNotIn("rain_forecast_48h", rules)
        self.assertNotIn("low_temp", rules)
        for probability, expected in ((59.9, False), (60, True)):
            rules = self.generate(weather={"forecast_max_rain_prob_48h_pct": probability})["guardrails"]
            self.assertEqual(any(item["code"] == "rain_forecast_48h" for item in rules), expected)

    def test_recalculate_and_shapefile_round_trip(self):
        for config in (self.config, {k: v for k, v in self.spray_payload().items() if k != "pest_hotspots"}):
            with self.subTest(map_type=config["map_type"]):
                result = self.generate(**config)
                zones = copy.deepcopy(result["zones"])
                request = config | {"zones": zones, "source_mode": result["sourceMode"]}
                summary = self.post("recalculate", request).json()["summary"]
                self.assertEqual(summary, result["summary"])
                first = zones["features"][0]["properties"]
                first["rate_level"] = "skip"
                key = "total_n_kg" if config["map_type"] == "fertilize" else "total_dose"
                self.assertLess(self.post("recalculate", request).json()["summary"][key], summary[key])
                response = self.post("export/shapefile", dict(map_type=config["map_type"], zones=zones))
                self.assertEqual(response.headers["content-type"], "application/zip")
                with TemporaryDirectory() as directory, ZipFile(BytesIO(response.content)) as archive:
                    self.assertEqual(set(archive.namelist()),
                                     {f"prescription.{ext}" for ext in ("shp", "shx", "dbf", "prj", "cpg")})
                    self.assertEqual(archive.read("prescription.cpg").strip(), b"UTF-8")
                    archive.extractall(directory)
                    frame = gpd.read_file(Path(directory) / "prescription.shp")
                self.assertEqual(frame.crs.to_epsg(), 4326)
                self.assertEqual(len(frame), len(zones["features"]))
                self.assertTrue(all(len(column) <= 10 for column in frame.columns))
                self.assertTrue(frame.geometry.is_valid.all())
                self.assertTrue(frame.geometry.iloc[0].equals(shape(zones["features"][0]["geometry"])))
                if config["map_type"] == "fertilize":
                    self.assertEqual(frame.iloc[0].n_kg_mu, 0)
                    self.assertEqual(frame.iloc[1].cao_kg_mu, zones["features"][1]["properties"]["amount_ca"])
                else:
                    self.assertEqual(frame.iloc[0].dose_mu, 0)
                    self.assertEqual(frame.iloc[1].dose_unit, "g/亩")
