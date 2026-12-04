import base64
from functools import lru_cache
from io import BytesIO
import os
from pathlib import Path
from threading import Lock
from uuid import uuid4

from fastapi import APIRouter, File, Form, HTTPException, UploadFile
import numpy as np
from PIL import ExifTags, Image, ImageDraw, ImageOps, UnidentifiedImageError
from pydantic import BaseModel, Field
import rasterio
from rasterio.enums import ColorInterp
from rasterio.errors import RasterioError
from rasterio.warp import transform
from pyproj import Geod

from .catalog import LABEL_MAP, SAMPLES

router = APIRouter(prefix="/pest", tags=["Pest"])
MODEL_LOCK = Lock()
MAX_PIXELS = 32_000_000


def model_path():
    return Path(os.getenv("PEST_MODEL_PATH", "weights/peanut_pest_v8.pt")).resolve()


def demo_enabled():
    return os.getenv("PEST_DEMO_MODE", "").lower() == "true"


@router.get("/model-status")
def model_status():
    path = model_path()
    configured = path.is_file()
    ready = False
    error = "MODEL_NOT_CONFIGURED"
    if configured:
        try:
            with MODEL_LOCK:
                load_model(path, path.stat().st_mtime_ns)
            ready, error = True, None
        except Exception:
            error = "MODEL_INVALID"
    return dict(ready=ready, configured=configured, error=error, demoMode=demo_enabled(), labels=list(LABEL_MAP.values()),
                demoSamples=[dict(key=k, name=v["name"]) for k, v in SAMPLES.items()])


def detection(label, confidence, bbox, size):
    x1, y1, x2, y2 = bbox
    return dict(type=label["type"], name=label["name"], confidence=confidence, bbox=bbox,
                areaRatio=(x2 - x1) * (y2 - y1) / (size[0] * size[1]))


@lru_cache(maxsize=1)
def load_model(path, modified):
    from ultralytics import YOLO
    model = YOLO(str(path), task="detect")
    if set(model.names) != set(LABEL_MAP) or any(
            model.names[i] not in {label["name"], label["key"]} for i, label in LABEL_MAP.items()):
        raise ValueError("Weights must contain the eight configured peanut pest classes in order")
    return model


def require_weights():
    path = model_path()
    if not path.is_file():
        raise HTTPException(503, detail={"code": "MODEL_NOT_CONFIGURED", "message": "Peanut weights are missing"})
    return path


def infer(image):
    path = require_weights()
    with MODEL_LOCK:
        model = load_model(path, path.stat().st_mtime_ns)
        boxes = model.predict(image, conf=0.45, iou=0.5, verbose=False)[0].boxes
        return [detection(LABEL_MAP[int(cls)], float(conf), box, image.size)
                for cls, conf, box in zip(boxes.cls.tolist(), boxes.conf.tolist(), boxes.xyxy.tolist())
                if box[2] > box[0] and box[3] > box[1]]


def demo_image(label):
    image = Image.new("RGB", (640, 480), "#30291d")
    draw = ImageDraw.Draw(image)
    draw.line((320, 430, 320, 95), fill="#799659", width=12)
    for x, y in [(95, 85), (325, 85), (100, 235), (325, 235)]:
        draw.ellipse((x, y, x + 215, y + 140), fill="#457535", outline="#84a45f", width=3)
        draw.line((x + 12, y + 73, x + 202, y + 64), fill="#7f9c50", width=3)
    i = label["id"]
    if i in (0, 1, 4, 5):
        color = {0: "#543225", 1: "#df7634", 4: "#202a10", 5: "#d5483d"}[i]
        for x, y in [(400, 133), (449, 128), (431, 166), (474, 155)]:
            r = 15 if i < 2 else 8
            draw.ellipse((x-r, y-r, x+r, y+r), fill=color, outline="#ebc96f", width=2)
        box = [385, 113, 490, 182]
    elif i in (2, 3):
        draw.ellipse((299, 350, 337, 429), fill="#26180f" if i == 2 else "#eee4d0")
        if i == 3:
            for x, y in [(301, 376), (319, 399), (325, 358), (301, 416)]:
                draw.ellipse((x, y, x+8, y+8), fill="#9b5430")
        box = [299, 350, 338, 430]
    else:
        x, y = (455, 393) if i == 6 else (444, 305)
        draw.arc((x-49, y-35, x+49, y+35), 15, 292,
                 fill="#f2ddab" if i == 6 else "#b4c457", width=17)
        draw.ellipse((x+34, y+8, x+49, y+24), fill="#995635")
        box = [x-50, y-36, x+50, y+36]
    return image, [detection(label, 0.96, box, image.size)]


def gps(image):
    try:
        tags = image.getexif().get_ifd(ExifTags.IFD.GPSInfo)
        signed = []
        for v, ref, directions in [(2, 1, "NS"), (4, 3, "EW")]:
            d, m, s = map(float, tags[v])
            direction = tags[ref]
            if not isinstance(direction, str) or direction not in tuple(directions):
                return None
            if not (d >= 0 and 0 <= m < 60 and 0 <= s < 60):
                return None
            signed.append((d + m / 60 + s / 3600) * (-1 if direction == directions[1] else 1))
        return coordinates(*signed)
    except (KeyError, TypeError, ValueError, OverflowError, ZeroDivisionError, OSError):
        return None


def coordinates(lat, lng):
    return dict(lat=lat, lng=lng) if -90 <= lat <= 90 and -180 <= lng <= 180 else None


def result(image, boxes, simulated, **metadata):
    return dict(width=image.width, height=image.height, detections=boxes, simulated=simulated, **metadata)


@router.post("/detect")
def detect(file: UploadFile | None = File(None), demo_sample: str | None = Form(None),
           demo_mode: bool = Form(False)):
    if demo_sample is not None or demo_mode or demo_enabled():
        label = SAMPLES.get(demo_sample if demo_sample is not None else "leaf_spot")
        if label is None:
            raise HTTPException(422, "Unknown demo_sample")
        image, boxes = demo_image(label)
        png = BytesIO()
        image.save(png, format="PNG")
        return result(image, boxes, True, imageBase64=base64.b64encode(png.getvalue()).decode("ascii"))
    require_weights()
    if file is None:
        raise HTTPException(422, "An image file is required")
    try:
        with Image.open(file.file) as source:
            formats = {"JPEG": "jpg", "PNG": "png", "WEBP": "webp"}
            if source.format not in formats or source.width * source.height > MAX_PIXELS:
                raise HTTPException(422, "Unsupported image type or dimensions")
            location = gps(source)
            image_format = formats[source.format]
            image = ImageOps.exif_transpose(source).convert("RGB")
    except (UnidentifiedImageError, OSError, Image.DecompressionBombError) as exc:
        raise HTTPException(422, "Invalid image") from exc
    return result(image, infer(image), False, exifGps=location, imageFormat=image_format)


class GeoRequest(BaseModel):
    tif_path: str = Field(min_length=1, max_length=1024)
    red_band: int = Field(default=3, ge=1)
    nir_band: int = Field(default=4, ge=1)


def render_rgb(ds, request):
    color = {value: i for i, value in enumerate(ds.colorinterp, 1)}
    rgb = [ColorInterp.red, ColorInterp.green, ColorInterp.blue]
    if all(c in color for c in rgb):
        indexes = [color[c] for c in rgb]
    elif max(request.red_band, request.nir_band) <= ds.count:
        indexes = [request.nir_band, request.red_band, request.red_band]
    else:
        raise ValueError("GeoTIFF needs RGB or red/NIR bands")
    channels = []
    for index in indexes:
        band = ds.read(index, masked=True).astype("float32").filled(np.nan)
        valid = np.isfinite(band)
        channel = np.zeros(band.shape, dtype="uint8")
        if valid.any():
            values = band[valid]
            lo, hi = np.percentile(values, [2, 98])
            if hi > lo:
                channel[valid] = np.clip((values - lo) * (255 / (hi - lo)), 0, 255).astype("uint8")
            else:
                channel[valid] = 128
        channels.append(channel)
    return Image.fromarray(np.stack(channels, axis=-1))


def geo(ds, box):
    if not ds.crs or ds.transform.is_identity or ds.transform.determinant == 0:
        return None, None
    x1, y1, x2, y2 = box
    corners = [ds.transform * p for p in
               [((x1+x2)/2, (y1+y2)/2), (x1, y1), (x2, y1), (x2, y2), (x1, y2)]]
    try:
        lng, lat = transform(ds.crs, "EPSG:4326", *zip(*corners))
        if not all(coordinates(y, x) for x, y in zip(lng, lat)):
            return None, None
        area, _ = Geod(ellps="WGS84").polygon_area_perimeter(lng[1:], lat[1:])
        return coordinates(lat[0], lng[0]), abs(area) * 0.0015
    except (RasterioError, ValueError):
        return None, None


@router.post("/detect-geotiff")
def geotiff(request: GeoRequest):
    root = Path(os.getenv("PATROL_IMAGE_DIRECTORY", "../.local/patrol-images")).resolve()
    relative = Path(request.tif_path)
    source = (root / relative).resolve()
    if (relative.is_absolute() or not source.is_relative_to(root) or not source.is_file()
            or source.suffix.lower() not in {".tif", ".tiff"}):
        raise HTTPException(404, "GeoTIFF not found")
    simulated = source.is_relative_to(root / "demo")
    if not simulated:
        require_weights()
    try:
        with rasterio.open(source, driver="GTiff") as ds:
            if ds.width * ds.height > MAX_PIXELS:
                raise ValueError("GeoTIFF dimensions exceed limit")
            image = render_rgb(ds, request)
            if simulated:
                # NDVI demos mask pixels outside the polygon. Place the synthetic spot on a valid pixel.
                mask = ds.read_masks(request.red_band)
                cy, cx = ds.height // 2, ds.width // 2
                if not mask[cy, cx]:
                    points = np.argwhere(mask)
                    if not points.size:
                        raise ValueError("Demo GeoTIFF has no valid pixels")
                    cy, cx = map(int, points[len(points) // 2])
                rx, ry = max(1, ds.width // 20), max(1, ds.height // 20)
                box = [max(0, cx-rx), max(0, cy-ry), min(ds.width, cx+rx), min(ds.height, cy+ry)]
                ImageDraw.Draw(image).ellipse((box[0], box[1], box[2]-1, box[3]-1), fill="#834325")
                boxes = [detection(SAMPLES["leaf_spot"], 0.96, box, image.size)]
            else:
                boxes = infer(image)
            for item in boxes:
                item["geoLocation"], item["areaMu"] = geo(ds, item["bbox"])
    except (RasterioError, ValueError, IndexError) as exc:
        raise HTTPException(422, str(exc)) from exc
    directory = root / "pest" / "previews"
    directory.mkdir(parents=True, exist_ok=True)
    filename = f"{uuid4().hex}.png"
    image.save(directory / filename, format="PNG")
    return result(image, boxes, simulated, previewFile=filename)
