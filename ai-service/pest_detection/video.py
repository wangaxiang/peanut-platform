"""Decode bounded, uniformly spaced video samples using OpenCV."""
import base64
import math
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory

import cv2
import numpy as np
from PIL import Image

MAX_BYTES = 50 * 1024**2
MAX_VIDEO_PIXELS = 32_000_000
MAX_DURATION = 60
MAX_SAMPLES = 16


def sample_frame(frame):
    height, width = frame.shape[:2]
    if not 0 < width * height <= MAX_VIDEO_PIXELS:
        raise ValueError("Unsupported video dimensions")
    if max(height, width) > 1920:
        ratio = 1920 / max(height, width)
        frame = cv2.resize(frame, (max(1, round(width*ratio)), max(1, round(height*ratio))),
                           interpolation=cv2.INTER_AREA)
    return Image.fromarray(cv2.cvtColor(frame, cv2.COLOR_BGR2RGB))


def sequential_samples(stream, fps):
    samples = []
    stride, last_bucket = 1, -1
    duration, first_pts, last_pts = 0.0, None, None
    # Enforce a decode budget even when both the frame count and timestamps are missing.
    for index in range(MAX_DURATION * 240 + 1):
        ok, frame = stream.read()
        if not ok or frame is None:
            break
        pts = stream.get(cv2.CAP_PROP_POS_MSEC) / 1000
        if math.isfinite(pts) and pts >= 0 and (last_pts is None or pts > last_pts):
            if first_pts is None:
                first_pts = pts
            duration = max(duration, pts - first_pts)
            last_pts = pts
        elif fps:
            duration = max(duration, index / fps)
        if duration >= MAX_DURATION:
            raise ValueError("Video exceeds 60 seconds")
        bucket = int(duration)
        if bucket > last_bucket and bucket % stride == 0:
            samples.append((duration, sample_frame(frame)))
            last_bucket = bucket
            if len(samples) > MAX_SAMPLES:
                stride *= 2
                samples = [(time, image) for time, image in samples if int(time) % stride == 0]
    else:
        raise ValueError("Video duration could not be verified")
    if not samples:
        raise ValueError("Video could not decode a sampled frame")
    if index > 1 and not fps and not duration:
        raise ValueError("Video duration could not be verified")
    return min(MAX_DURATION, duration + (1 / fps if fps else 0)), samples


def sample_video(upload):
    extension = Path(upload.filename or "").suffix.lower()
    if extension not in {".mp4", ".mov", ".webm"}:
        raise ValueError("Expected .mp4, .mov or .webm")
    with TemporaryDirectory(prefix="peanut-video-") as directory:
        path = Path(directory) / ("upload" + extension)
        total = 0
        with path.open("wb") as output:
            while chunk := upload.file.read(1024**2):
                total += len(chunk)
                if total > MAX_BYTES:
                    raise ValueError("Video exceeds 50 MB")
                output.write(chunk)
        stream = cv2.VideoCapture(str(path))
        try:
            if not stream.isOpened():
                raise ValueError("Video could not be opened")
            fps = stream.get(cv2.CAP_PROP_FPS)
            fps = fps if math.isfinite(fps) and fps > 0 else None
            frames = stream.get(cv2.CAP_PROP_FRAME_COUNT)
            w, h = stream.get(cv2.CAP_PROP_FRAME_WIDTH), stream.get(cv2.CAP_PROP_FRAME_HEIGHT)
            if w * h > MAX_VIDEO_PIXELS:
                raise ValueError("Unsupported video dimensions")
            if fps is None or not math.isfinite(frames) or frames < 1:
                return sequential_samples(stream, fps)

            duration = frames / fps
            if duration > MAX_DURATION:
                raise ValueError("Video exceeds 60 seconds")
            limit = min(MAX_SAMPLES, max(1, math.ceil(duration)), int(frames))
            indexes = np.unique(np.linspace(0, max(0, frames - 2), limit, dtype=int))
            samples = []
            for index in indexes:
                if not stream.set(cv2.CAP_PROP_POS_FRAMES, int(index)) and index != 0:
                    continue
                ok, frame = stream.read()
                if not ok or frame is None:
                    continue
                pts = stream.get(cv2.CAP_PROP_POS_MSEC) / 1000
                timestamp = pts if math.isfinite(pts) and 0 < pts <= duration else int(index) / fps
                samples.append((timestamp, sample_frame(frame)))
            if samples:
                return duration, samples
            stream.release()
            stream = cv2.VideoCapture(str(path))
            return sequential_samples(stream, fps)
        finally:
            stream.release()


def jpeg(image, thumbnail=False):
    if thumbnail:
        image = image.copy()
        image.thumbnail((320, 320))
    encoded = BytesIO()
    image.save(encoded, format="JPEG", quality=85)
    return base64.b64encode(encoded.getvalue()).decode("ascii")


def summarize(duration, samples, results):
    classes, ranked = {}, []
    for index, ((timestamp, image), boxes) in enumerate(zip(samples, results, strict=True)):
        if not boxes:
            continue
        ranked.append((timestamp, image, boxes, index))
        for name in {box["name"] for box in boxes}:
            scores = [box["confidence"] for box in boxes if box["name"] == name]
            entry = classes.setdefault(name, dict(name=name, frames=0, instances=0, maxConfidence=0.0))
            entry["frames"] += 1
            entry["instances"] += len(scores)
            entry["maxConfidence"] = max(entry["maxConfidence"], max(scores))
    ranked.sort(key=lambda frame: (len({box["name"] for box in frame[2]}),
                                    max(box["confidence"] for box in frame[2])), reverse=True)
    _, main, boxes, primary = ranked[0] if ranked else (*samples[0], [], 0)
    keyframes = []
    for timestamp, image, boxes_at_time, _ in sorted(ranked[:4], key=lambda frame: frame[0]):
        best = max(boxes_at_time, key=lambda box: box["confidence"])
        keyframes.append(dict(timestampSec=round(timestamp, 3), name=best["name"], confidence=best["confidence"],
                              thumbnailBase64=jpeg(image, thumbnail=True)))
    return dict(durationSec=round(duration, 3), sampledFrames=len(samples), affectedFrames=len(ranked),
                infectionRate=round(len(ranked) / len(samples), 4), classSummary=list(classes.values()),
                width=main.width, height=main.height, imageBase64=jpeg(main), imageFormat="jpg",
                detections=boxes, keyFrames=keyframes, simulated=False), primary
