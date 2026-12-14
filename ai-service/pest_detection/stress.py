"""Extract and rank connected low-NDVI patches."""
import cv2
import numpy as np
from rasterio.enums import ColorInterp
from rasterio.errors import RasterioError
from rasterio.features import shapes
from rasterio.warp import transform
from pyproj import Geod
from pyproj.exceptions import ProjError


def stress_zones(dataset, red, nir, geo):
    if red == nir or max(red, nir) > dataset.count or dataset.colorinterp[nir - 1] == ColorInterp.alpha:
        return [], None, []
    r, n = (dataset.read(band, masked=True).astype("float32").filled(np.nan) for band in (red, nir))
    total = r + n
    valid = np.isfinite(total) & (r >= 0) & (n >= 0) & (total > 0)
    ndvi = np.divide(n - r, total, out=np.full_like(r, np.nan), where=valid)
    count, labels, stats, centers = cv2.connectedComponentsWithStats((ndvi < .30).astype("uint8"), connectivity=8)
    sums = np.bincount(labels.ravel(), weights=np.where(labels > 0, ndvi, 0).ravel(), minlength=count)
    means = sums[1:] / stats[1:, cv2.CC_STAT_AREA]
    ranks = stats[1:, cv2.CC_STAT_AREA] * (.30 - means)
    top = np.argsort(-ranks, kind="stable")[:5] + 1
    zones, zone_ids = [], []
    geod = Geod(ellps="WGS84")
    for index in top:
        x, y, w, h, _ = map(int, stats[index])
        cx, cy = map(float, centers[index])
        try:
            location, _ = geo(dataset, (cx, cy, cx, cy))
            area = None
            if location is not None:
                patch = (labels[y:y+h, x:x+w] == index).astype("uint8")
                area = 0.0
                for polygon, _ in shapes(patch, mask=patch.astype(bool),
                                         transform=dataset.window_transform(((y, y+h), (x, x+w)))):
                    for i, ring in enumerate(polygon["coordinates"]):
                        lng, lat = transform(dataset.crs, "EPSG:4326", *zip(*ring))
                        value, _ = geod.polygon_area_perimeter(lng, lat)
                        if not np.isfinite(value):
                            raise ValueError("Invalid projected patch area")
                        area += abs(value) * (.0015 if i == 0 else -.0015)
            elif dataset.crs and not dataset.transform.is_identity and dataset.transform.determinant != 0:
                continue
        except (RasterioError, ValueError, ProjError):
            continue
        zone_ids.append(index)
        zones.append(dict(bbox=[x, y, x+w, y+h], geoLocation=location, areaMu=area,
                          meanNdvi=round(float(means[index-1]), 4), matchedDetectionCount=0, needsGroundCheck=True))
    return zones, labels, zone_ids


def match_detections(zones, labels, ids, detections):
    if not zones:
        return
    counts = {int(index): 0 for index in ids}
    for item in detections:
        x1, y1, x2, y2 = item["bbox"]
        x1, y1 = max(0, int(np.floor(x1))), max(0, int(np.floor(y1)))
        x2, y2 = int(np.ceil(x2)), int(np.ceil(y2))
        hits = np.unique(labels[y1:y2, x1:x2])
        for index in hits:
            if index in counts:
                counts[index] += 1
    for zone, index in zip(zones, ids, strict=True):
        zone["matchedDetectionCount"] = counts[index]
        zone["needsGroundCheck"] = counts[index] == 0
