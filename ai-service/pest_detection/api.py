import base64
import json
from typing import Annotated, Literal
from io import BytesIO
import struct
from datetime import datetime
import os
from pathlib import Path
from time import perf_counter
from uuid import uuid4

from fastapi import APIRouter, File, Form, HTTPException, Response, UploadFile
import numpy as np
from PIL import ExifTags, Image, ImageDraw, ImageOps, UnidentifiedImageError
from pydantic import BaseModel, Field
import rasterio
from rasterio.enums import ColorInterp
from rasterio.errors import RasterioError
from rasterio.warp import transform
from pyproj import Geod

from .catalog import LABEL_MAP, SAMPLES
from .demo import specimen
from .metrics import read_history, read_metrics
from .engine import LOG, MODEL_LOCK, load_model, onnx_path, predict, prefer_onnx, select_engine
from . import explain, slicing, video
from .agronomic_fusion import router as fusion_router
from .stress import match_detections, stress_zones

try:
    from pi_heif import register_heif_opener
except ImportError:
    pass
else:
    register_heif_opener()

router = APIRouter(prefix="/pest", tags=["Pest"])
router.include_router(fusion_router)
SlicingMode = Literal["auto", "standard", "fixed_sahi", "adaptive"]
MAX_PIXELS = 32_000_000
MAX_DECODE_PIXELS = 100_000_000


def model_path():
    return Path(os.getenv("PEST_MODEL_PATH", "weights/peanut_pest_v8.pt")).resolve()


def demo_enabled():
    return os.getenv("PEST_DEMO_MODE", "").lower() == "true"


@router.get("/model-status")
def model_status():
    path = model_path()
    try:
        weight_size = path.stat().st_size if path.is_file() else None
    except OSError:
        weight_size = None
    artifact = onnx_path(path) if prefer_onnx() else None
    configured = weight_size is not None or artifact is not None
    ready = False
    error = "MODEL_NOT_CONFIGURED"
    engine, onnx_ready = None, False
    if configured:
        try:
            with MODEL_LOCK:
                _, engine = select_engine(path)
            ready, error = True, None
        except Exception:
            error = "MODEL_INVALID"
        onnx_ready = engine == "onnxruntime"
    return dict(ready=ready, configured=configured, error=error, demoMode=demo_enabled(), labels=list(LABEL_MAP.values()),
                weightFileSizeMb=round(weight_size / 1024**2, 4) if weight_size is not None else None,
                engine=engine, onnxReady=onnx_ready, history=read_history(path),
                onnxFileSizeMb=file_size(path.with_suffix(".onnx")),
                metrics=read_metrics(path), classMapping=[dict(id=i, name=label["name"]) for i, label in LABEL_MAP.items()],
                demoSamples=[dict(key=k, name=v["name"]) for k, v in SAMPLES.items()])


def detection(label, confidence, bbox, size):
    x1, y1, x2, y2 = bbox
    return dict(type=label["type"], name=label["name"], confidence=confidence, bbox=bbox,
                areaRatio=(x2 - x1) * (y2 - y1) / (size[0] * size[1]))


def file_size(path):
    try:
        return round(path.stat().st_size / 1024**2, 4)
    except OSError:
        return None


def require_weights():
    path = model_path()
    if not path.is_file() and not (prefer_onnx() and onnx_path(path)):
        raise HTTPException(503, detail={"code": "MODEL_NOT_CONFIGURED", "message": "Peanut weights are missing"})
    return path


def thresholds(path):
    metrics = read_metrics(path)
    return {i: row.get("optimalConf") or slicing.DEFAULT_CONF
            for i, row in enumerate(metrics["perClass"])} if metrics else {}


def classify(candidates, limits, size, suspected_limit=10):
    confirmed, suspected = [], []
    for cls, score, box in sorted(candidates, key=lambda row: -row[1]):
        if score < slicing.MIN_CONF:
            continue
        accepted = score >= limits.get(cls, slicing.DEFAULT_CONF)
        item = detection(LABEL_MAP[cls], score, box, size)
        item["tier"] = "confirmed" if accepted else "suspected"
        (confirmed if accepted else suspected).append(item)
    return confirmed, suspected[:suspected_limit]


def execute(path, operation):
    with MODEL_LOCK:
        model, engine = select_engine(path)
        started = perf_counter()
        try:
            output = operation(model, engine)
        except RuntimeError:
            if engine != "onnxruntime":
                raise
            LOG.warning("ONNX inference failed, retrying with PyTorch", exc_info=True)
            model, engine = load_model(path, path.stat().st_mtime_ns), "pytorch"
            output = operation(model, engine)
        return output, engine, round((perf_counter() - started) * 1000, 1)


def infer(image, mode="auto", tta=None, priority=(), path=None, include_uncertainty=True, suspected_limit=10):
    path = path if path is not None else require_weights()
    limits = thresholds(path)
    if tta is None:
        tta = os.getenv("PEST_TTA_UNCERTAINTY", "false").lower() == "true"

    def run(model, engine):
        def single(frame):
            return predict(model, engine, [frame])[0]

        candidates, count, resolved_mode = slicing.scan(image, single, mode, limits, priority)
        confirmed, suspected = classify(candidates, limits, image.size, suspected_limit)
        signals = {}
        if include_uncertainty:
            repeat = tta and (bool(suspected) or any(box["confidence"] < .65 for box in confirmed))
            signals["uncertainty"] = slicing.uncertainty(image, candidates, single if repeat else None)
        return dict(detections=confirmed, suspectedDetections=suspected, tileCount=count,
                    slicingMode=resolved_mode, **signals)

    output, engine, elapsed = execute(path, run)
    return dict(output, engine=engine, inferenceMs=elapsed)



def demo_image(sample_key):
    image, regions = specimen(sample_key)
    return image, [detection(SAMPLES[sample_key], score, list(box), image.size)
                   for score, box in zip((0.94, 0.86, 0.79), regions)]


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
           demo_mode: bool = Form(False), slicing_mode: Annotated[SlicingMode, Form()] = "auto",
           tta: Annotated[bool | None, Form()] = None):
    if demo_sample is not None or demo_mode or demo_enabled():
        sample = demo_sample if demo_sample is not None else "leaf_spot"
        if sample not in SAMPLES:
            raise HTTPException(422, "Unknown demo_sample")
        image, boxes = demo_image(sample)
        png = BytesIO()
        image.save(png, format="PNG")
        return result(image, boxes, True, imageBase64=base64.b64encode(png.getvalue()).decode("ascii"))
    require_weights()
    if file is None:
        raise HTTPException(422, "An image file is required")
    image, location, image_format, captured_at = read_image(file)
    prediction = infer(image, slicing_mode, tta)
    return result(image, prediction["detections"], False, exifGps=location, imageFormat=image_format, capturedAt=captured_at,
                  **{key: value for key, value in prediction.items() if key != "detections"})


def read_image(file):
    try:
        with Image.open(file.file) as source:
            formats = {"JPEG": "jpg", "PNG": "png", "WEBP": "webp", "HEIF": "jpg", "BMP": "jpg"}
            pixels = source.width * source.height
            if source.format not in formats or pixels > MAX_DECODE_PIXELS:
                raise HTTPException(422, "Unsupported image type or dimensions")
            location = gps(source)
            image_format = formats[source.format]
            captured_at = exif_capture_time(source)
            size = None
            if pixels > MAX_PIXELS:
                scale = (MAX_PIXELS / pixels) ** 0.5
                width, height = max(1, int(source.width * scale)), max(1, int(source.height * scale))
                size = (min(width, MAX_PIXELS // height), height) if width >= height else (
                    width, min(height, MAX_PIXELS // width))
                source.draft(source.mode, size)
            is_16bit_png = source.format == "PNG" and (source.mode.startswith("I;16") or source.mode == "I")
            if is_16bit_png:
                # Pillow clips I;16 values when converting directly to RGB.
                image = Image.fromarray((np.asarray(source, dtype=np.uint16) >> 8).astype(np.uint8))
                image.info = source.info.copy()
            else:
                image = source
            if size is not None:
                image.thumbnail(size, Image.Resampling.LANCZOS)
            image = ImageOps.exif_transpose(image).convert("RGB")
    except (UnidentifiedImageError, OSError, Image.DecompressionBombError, ValueError,
            SyntaxError, EOFError, struct.error) as exc:
        raise HTTPException(422, "Invalid image") from exc
    return image, location, image_format, captured_at


def exif_capture_time(image):
    try:
        tags = image.getexif().get_ifd(ExifTags.IFD.Exif)
        local, offset = tags.get(36867), tags.get(36881)
        if not isinstance(local, str) or not isinstance(offset, str):
            return None
        return datetime.strptime(local + offset, "%Y:%m:%d %H:%M:%S%z").isoformat()
    except (OSError, TypeError, ValueError):
        return None


@router.post("/explain")
def explain_image(file: UploadFile | None = File(None), demo_sample: str | None = Form(None),
                  reference_boxes: Annotated[str | None, Form()] = None):
    if file is not None and reference_boxes is not None:
        image, _, _, _ = read_image(file)
        try:
            boxes = json.loads(reference_boxes)
            if not isinstance(boxes, list) or len(boxes) > 1000:
                raise ValueError("Invalid reference boxes")
            for item in boxes:
                x1, y1, x2, y2 = item["bbox"]
                if not (0 <= x1 < x2 <= image.width and 0 <= y1 < y2 <= image.height
                        and 0 <= item["confidence"] <= 1):
                    raise ValueError("Invalid reference box")
        except (ValueError, TypeError, KeyError) as error:
            raise HTTPException(422, "Invalid reference boxes") from error
        return Response(explain.heatmap_png(image, boxes), media_type="image/png",
                        headers={"X-Explain-Method": "simulated-box-saliency"})
    if demo_sample is not None or demo_enabled():
        sample = demo_sample if demo_sample is not None else "leaf_spot"
        if sample not in SAMPLES:
            raise HTTPException(422, "Unknown demo_sample")
        image, boxes = demo_image(sample)
        return Response(explain.heatmap_png(image, boxes), media_type="image/png",
                        headers={"X-Explain-Method": "simulated-box-saliency"})
    if file is None:
        raise HTTPException(422, "An image file is required")
    image, _, _, _ = read_image(file)
    path = require_weights()
    with MODEL_LOCK:
        model, engine = select_engine(path)
        if engine == "pytorch":
            features = explain.eigen_cam(model, image)
            return Response(explain.heatmap_png(image, activation=features), media_type="image/png",
                            headers={"X-Explain-Method": "eigen-cam"})
    output = infer(image, include_uncertainty=False)
    return Response(explain.heatmap_png(image, output["detections"] + output["suspectedDetections"]),
                    media_type="image/png", headers={"X-Explain-Method": "box-saliency"})


@router.post("/detect-video")
def detect_video(file: UploadFile = File(...)):
    path = require_weights()
    try:
        duration, samples = video.sample_video(file)
    except ValueError as exc:
        raise HTTPException(422, str(exc)) from exc
    limits = thresholds(path)

    def run(model, engine):
        images = [image for _, image in samples]
        return [rows for offset in range(0, len(images), 4)
                for rows in predict(model, engine, images[offset:offset+4])]

    output, engine, elapsed = execute(path, run)
    tiers = [classify(rows, limits, image.size) for rows, (_, image) in zip(output, samples, strict=True)]
    summary, primary = video.summarize(duration, samples, [confirmed for confirmed, _ in tiers])
    return dict(summary, engine=engine, inferenceMs=elapsed, slicingMode="standard", tileCount=1,
                suspectedDetections=tiers[primary][1],
                uncertainty=slicing.uncertainty(samples[primary][1], output[primary]))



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
            zones, stress_labels, stress_ids = stress_zones(ds, request.red_band, request.nir_band, geo)
            metadata = {}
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
                metadata = infer(image, "adaptive" if zones else "auto", priority=[zone["bbox"] for zone in zones])
                boxes = metadata.pop("detections")
            for item in boxes + metadata.get("suspectedDetections", []):
                item["geoLocation"], item["areaMu"] = geo(ds, item["bbox"])
            if not simulated:
                match_detections(zones, stress_labels, stress_ids, boxes)
    except (RasterioError, ValueError, IndexError) as exc:
        raise HTTPException(422, str(exc)) from exc
    directory = root / "pest" / "previews"
    directory.mkdir(parents=True, exist_ok=True)
    filename = f"{uuid4().hex}.png"
    image.save(directory / filename, format="PNG")
    return result(image, boxes, simulated, previewFile=filename, ndviStressZones=zones, **metadata)
