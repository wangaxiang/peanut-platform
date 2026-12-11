"""Build clipped metric grid cells and attach spatial prescription inputs."""
from contextlib import ExitStack
import math
import os
from pathlib import Path, PureWindowsPath
from typing import Any

import numpy as np
from pydantic import BaseModel, Field
from pyproj import Transformer
import rasterio
from rasterio.errors import WindowError
from rasterio.features import geometry_mask, geometry_window
from shapely import transform
from shapely.geometry import Point, box, mapping, shape
from shapely.ops import unary_union

from .agronomy_rules import (
    CHEMICALS, LABEL_NOTICE, SOIL_REFERENCE, NonNegative, PrescriptionConfig,
    SoilType, fertilizer_zone, guardrails, spray_zone, summarize,
)

SQM_PER_MU = 666.67
WGS84 = "EPSG:4326"


class Location(BaseModel):
    lng: float = Field(ge=-180, le=180)
    lat: float = Field(ge=-90, le=90)


class SoilPoint(Location):
    soil_n_mg_kg: NonNegative | None = None
    soil_p_mg_kg: NonNegative | None = None
    soil_k_mg_kg: NonNegative | None = None


class GenerateRequest(PrescriptionConfig):
    field_geojson: dict[str, Any]
    grid_size_m: int = Field(15, ge=8, le=50)
    ndvi_path: str | None = None
    soil_type: SoilType = "壤土"
    soil_points: list[SoilPoint] = Field(default_factory=list)
    pest_hotspots: list[Location | dict[str, Any]] = Field(default_factory=list)


def geometry_from_geojson(obj, allowed_types):
    if not isinstance(obj, dict):
        raise ValueError("GeoJSON 几何必须是对象")
    if obj.get("type") == "Feature":
        obj = obj.get("geometry")
    if not isinstance(obj, dict) or obj.get("type") not in allowed_types:
        raise ValueError("GeoJSON 几何类型不受支持")
    try:
        geometry = shape(obj)
    except (TypeError, ValueError, KeyError, IndexError, AttributeError) as exc:
        raise ValueError("GeoJSON 坐标无效") from exc
    if geometry.is_empty or not geometry.is_valid:
        raise ValueError("GeoJSON 几何为空或无效")
    west, south, east, north = geometry.bounds
    if not (-180 <= west <= east <= 180 and -90 <= south <= north <= 90):
        raise ValueError("GeoJSON 坐标必须使用 WGS84")
    return geometry


POLYGONS = {"Polygon", "MultiPolygon"}


def reproject(geometry, project):
    return transform(geometry, lambda coordinates: np.column_stack(project(*coordinates.T)))


def field_polygon(obj):
    if obj.get("type") == "FeatureCollection":
        features = obj.get("features")
        if not isinstance(features, list) or not features:
            raise ValueError("地块必须至少包含一个多边形")
        return unary_union([geometry_from_geojson(feature, POLYGONS) for feature in features])
    return geometry_from_geojson(obj, POLYGONS)


def polygon_parts(geometry):
    if geometry.geom_type == "Polygon":
        yield geometry
    elif geometry.geom_type in {"MultiPolygon", "GeometryCollection"}:
        for part in geometry.geoms:
            yield from polygon_parts(part)


def metric_grid(field, size):
    min_x, min_y, max_x, max_y = field.bounds
    x_start, x_end = math.floor(min_x / size), math.ceil(max_x / size)
    y_start, y_end = math.floor(min_y / size), math.ceil(max_y / size)
    if (x_end - x_start) * (y_end - y_start) > 100_000:
        raise ValueError("网格超过 100000 格，请检查地块范围或增大网格尺寸")
    exterior = unary_union([part.exterior for part in polygon_parts(field)])
    for y in range(y_start, y_end):
        for x in range(x_start, x_end):
            clipped = field.intersection(box(x * size, y * size, (x + 1) * size, (y + 1) * size))
            parts = [part for part in polygon_parts(clipped) if part.area >= 0.005 * SQM_PER_MU]
            if parts:
                cell = unary_union(parts)
                yield cell, cell.distance(exterior) <= 1e-7


def safe_ndvi_path(relative):
    if relative is None:
        return None
    path = Path(relative)
    windows = PureWindowsPath(relative)
    if path.is_absolute() or windows.anchor or ".." in path.parts or ".." in windows.parts:
        raise ValueError("ndvi_path 必须是巡田影像目录内的相对路径")
    root = Path(os.getenv("PATROL_IMAGE_DIRECTORY", "../.local/patrol-images")).resolve()
    resolved = (root / path).resolve()
    if not resolved.is_relative_to(root):
        raise ValueError("ndvi_path 超出巡田影像目录")
    if resolved.suffix.lower() not in {".tif", ".tiff"}:
        raise ValueError("ndvi_path 必须指向 GeoTIFF")
    return resolved if resolved.is_file() else None


def ndvi_sample(src, geometry):
    shapes = [mapping(geometry)]
    try:
        window = geometry_window(src, shapes)
    except WindowError:
        return None
    band = src.read(1, window=window, masked=True)
    inside = geometry_mask(shapes, band.shape, src.window_transform(window), invert=True)
    valid = band.data[inside & ~np.ma.getmaskarray(band) & np.isfinite(band.data) & (band.data != -9999)]
    # Stabilize comparisons at decimal thresholds for float32 source pixels.
    return round(float(np.mean(valid, dtype=np.float64)), 7) if valid.size else None


def soil_interpolator(points, project, soil_type):
    samples = []
    for point in points:
        values = (point.soil_n_mg_kg, point.soil_p_mg_kg, point.soil_k_mg_kg)
        if all(value is not None for value in values):
            samples.append((project(point.lng, point.lat), values))
    if not samples:
        return "soil_type_baseline", lambda center: SOIL_REFERENCE[soil_type]
    if len(samples) == 1:
        return "sensor_single", lambda center: samples[0][1]
    positions, values = map(np.asarray, zip(*samples))

    def idw(center):
        distances = np.hypot(*(positions - (center.x, center.y)).T)
        coincident = distances <= 1e-6
        if coincident.any():
            return values[coincident].mean(axis=0)
        return np.average(values, weights=(distances.min() / distances) ** 2, axis=0)

    return "sensor_idw", idw


def generate(request):
    field = field_polygon(request.field_geojson)
    zone = min(60, int((field.centroid.x + 180) // 6) + 1)
    utm = f"EPSG:{32600 + zone}"
    project = Transformer.from_crs(WGS84, utm, always_xy=True).transform
    unproject = Transformer.from_crs(utm, WGS84, always_xy=True).transform
    source_mode = request.source_mode or ("pest_hotspot" if request.map_type == "spray" else "ndvi_soil")
    manual = source_mode == "template_manual"
    features = []
    with ExitStack() as stack:
        path = safe_ndvi_path(request.ndvi_path)
        src = stack.enter_context(rasterio.open(path, driver="GTiff")) if path is not None else None
        if src is not None:
            if src.crs is None:
                raise ValueError("NDVI GeoTIFF 缺少 CRS")
            to_raster = Transformer.from_crs(utm, src.crs.to_wkt(), always_xy=True).transform
        for zone_id, (cell, boundary) in enumerate(metric_grid(reproject(field, project), request.grid_size_m), 1):
            center = cell.centroid
            lng, lat = unproject(center.x, center.y)
            ndvi = ndvi_sample(src, reproject(cell, to_raster)) if src is not None else None
            props = dict(zone_id=zone_id, area_mu=cell.area / SQM_PER_MU, is_boundary=boundary,
                         center_lng=lng, center_lat=lat, ndvi_mean=ndvi)
            feature = dict(type="Feature", geometry=mapping(reproject(cell, unproject)), properties=props)
            features.append((feature, cell))
    if not features:
        raise ValueError("地块没有达到最小面积的有效网格")

    recommended = None
    alternatives = []
    if request.map_type == "fertilize":
        soil_source, interpolate = soil_interpolator(request.soil_points, project, request.soil_type)
        for feature, cell in features:
            props = feature["properties"]
            soil = interpolate(cell.centroid)
            props.update(zip(("soil_n_mg_kg", "soil_p_mg_kg", "soil_k_mg_kg"), map(float, soil)))
            props.update(soil_source=soil_source, **fertilizer_zone(request, soil, props["ndvi_mean"], manual))
    else:
        hotspots = []
        if not manual:
            for item in request.pest_hotspots:
                geometry = (Point(item.lng, item.lat) if isinstance(item, Location)
                            else geometry_from_geojson(item, POLYGONS | {"Point", "MultiPoint"}))
                hotspots.append(reproject(geometry, project))
        hotspot_geometry = unary_union(hotspots) if hotspots else None
        uniform = manual or (not hotspots and all(f["properties"]["ndvi_mean"] is None for f, _ in features))
        for feature, cell in features:
            props = feature["properties"]
            distance = cell.distance(hotspot_geometry) if hotspot_geometry is not None else math.inf
            props.update(uniform_reference=uniform, hotspot_distance_m=distance if hotspots else None,
                         **spray_zone(request, distance, props["ndvi_mean"], uniform))
        name, base, unit, _, rotations, method = CHEMICALS[request.target_pest_code]
        recommended = dict(name=name, base_dose_per_mu=base, dose_unit=unit, application_method=method,
                           compliance=LABEL_NOTICE)
        alternatives = [dict(name=name, compliance=LABEL_NOTICE) for name in rotations]
    zones = dict(type="FeatureCollection", features=[feature for feature, _ in features])
    return dict(sourceMode=source_mode, zones=zones, summary=summarize(zones, request),
                guardrails=guardrails(request), recommendedChemical=recommended, rotationAlternatives=alternatives)
