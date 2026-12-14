"""Validated Ultralytics backends for the dedicated peanut weights."""
from functools import lru_cache
import logging
import os
from threading import RLock

from PIL import Image

from .catalog import LABEL_MAP
from .peanut_sdnet import register_peanut_sdnet
from .slicing import MIN_CONF, clamp_box

MODEL_LOCK = RLock()
LOG = logging.getLogger(__name__)


@lru_cache(maxsize=4)
def load_model(path, modified):
    register_peanut_sdnet()
    from ultralytics import YOLO

    model = YOLO(str(path), task="detect")
    if set(model.names) != set(LABEL_MAP) or any(
            model.names[i] not in {label["name"], label["key"]} for i, label in LABEL_MAP.items()):
        raise ValueError("Weights must contain the eight configured peanut pest classes in order")
    return model


@lru_cache(maxsize=4)
def load_onnx(path, modified):
    model = load_model(path, modified)
    # Set up the actual Runtime backend before advertising readiness.
    model.predict(Image.new("RGB", (640, 640)), imgsz=640, rect=False, conf=MIN_CONF,
                  device="cpu", verbose=False, dnn=False)
    backend = model.predictor.model
    if not (getattr(backend, "format", None) == "onnx" or getattr(backend, "onnx", False)):
        raise ValueError("ONNX Runtime backend did not initialize")
    return model


def onnx_path(path):
    candidate = path.with_suffix(".onnx")
    return candidate if candidate.is_file() else None


def prefer_onnx():
    return os.getenv("PEST_PREFER_ONNX", "true").lower() == "true"


def select_engine(path):
    artifact = onnx_path(path) if prefer_onnx() else None
    if artifact:
        try:
            return load_onnx(artifact, artifact.stat().st_mtime_ns), "onnxruntime"
        except Exception:
            LOG.warning("Peanut ONNX could not initialize, falling back to PyTorch", exc_info=True)
    return load_model(path, path.stat().st_mtime_ns), "pytorch"


def predict(model, engine, images):
    kwargs = {"device": "cpu", "dnn": False} if engine == "onnxruntime" else {}
    # A static ONNX export accepts one image per call. PyTorch can batch frames.
    groups = [[image] for image in images] if engine == "onnxruntime" else [images]
    try:
        return [extract(result.boxes, result.orig_shape) for group in groups for result in model.predict(
            group, imgsz=640, rect=False, conf=MIN_CONF, iou=.5, verbose=False, **kwargs)]
    except Exception as exc:
        if engine == "onnxruntime":
            raise RuntimeError("ONNX Runtime prediction failed") from exc
        raise


def extract(boxes, shape):
    height, width = shape
    candidates = []
    for cls, score, box in zip(boxes.cls.tolist(), boxes.conf.tolist(), boxes.xyxy.tolist()):
        box = clamp_box(box, width, height)
        if int(cls) in LABEL_MAP and box[2] > box[0] and box[3] > box[1]:
            candidates.append((int(cls), float(score), box))
    return candidates
