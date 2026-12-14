import base64
from io import BytesIO
from types import SimpleNamespace
from pathlib import Path
import os
import shutil
from unittest.mock import Mock

import cv2
from fastapi import FastAPI
from fastapi.testclient import TestClient
import numpy as np
from PIL import Image
import pytest
import rasterio
from rasterio.enums import ColorInterp
from rasterio.transform import from_origin

from pest_detection import api, engine, explain, slicing, video
from pest_detection.training.benchmark_slicing import score
from pest_detection.training.evaluate import optimal_thresholds
from pest_detection.training.export_onnx import export_checkpoint


@pytest.fixture
def client():
    app = FastAPI()
    app.include_router(api.router)
    with TestClient(app) as test:
        yield test


def test_modes_count_calls_and_merge_duplicate_boxes():
    frame = Image.new("RGB", (1500, 800), "green")
    predict = Mock(return_value=[])
    _, count, mode = slicing.scan(frame, predict, "standard", {})
    assert (count, mode, predict.call_count) == (1, "standard", 1)
    predict.reset_mock()
    _, count, mode = slicing.scan(frame, predict, "fixed_sahi", {})
    assert 1 < count <= 17 and count == predict.call_count and mode == "fixed_sahi"
    _, count, mode = slicing.scan(Image.new("RGB", frame.size, "#8c531e"), predict, "auto", {})
    assert (count, mode) == (1, "adaptive")
    _, count, mode = slicing.scan(frame, predict, "auto", {})
    assert count > 1 and mode == "adaptive"
    tiles = slicing.windows(8000, 7000)
    assert len(tiles) <= 16 and all(x2-x1 == y2-y1 == 640 for x1, y1, x2, y2 in tiles)
    rows = slicing.merge([(0, .8, [0, 0, 10, 10]), (0, .4, [1, 0, 11, 10]), (1, .9, [0, 0, 10, 10])])
    assert len(rows) == 2
    assert rows[1][2][0] == pytest.approx(1/3)


def test_zero_blindspot_laas_slicing_efficiency_and_non_green_recovery():
    # 1. Zero-blindspot coverage on 16MP (4624x3472) phone photo in <= 9 overlapping tiles
    grid = slicing.coverage_windows(4624, 3472)
    assert 4 <= len(grid) <= 9
    # Verify center & corners are covered with zero gaps
    for px, py in ((0, 0), (2312, 1736), (4623, 3471), (1540, 1150), (3100, 2300)):
        assert any(x1 <= px < x2 and y1 <= py < y2 for x1, y1, x2, y2 in grid)

    # 2. Adaptive strictly uses fewer tiles than fixed_sahi on large green canopy image
    canopy = Image.new("RGB", (4624, 3472), (38, 128, 42))
    predict_empty = Mock(return_value=[])
    _, fixed_calls, _ = slicing.scan(canopy, predict_empty, "fixed_sahi", {})
    _, adaptive_calls, _ = slicing.scan(canopy, predict_empty, "adaptive", {})
    assert adaptive_calls < fixed_calls

    # 3. Non-green soil background with localized white-mold/grub contrast patch is recovered
    soil = Image.new("RGB", (1800, 1200), (130, 82, 42))
    soil.paste((235, 226, 200), (80, 80, 150, 150))

    def detect_spot(frame):
        if frame.size != soil.size and frame.getpixel((110, 110)) == (235, 226, 200):
            return [(6, .82, [80, 80, 150, 150])]
        return []

    boxes, calls, mode = slicing.scan(soil, detect_spot, "auto", {})
    assert mode == "adaptive" and 1 < calls <= 4
    assert boxes == [(6, .82, [80, 80, 150, 150])]

    # 4. Clipped fragment at interior tile boundary inside a full-image box is suppressed
    full_box = (7, .88, [600, 300, 900, 520])
    img_frag = Image.new("RGB", (1800, 1200), (40, 130, 45))
    img_frag.paste((220, 40, 40), (620, 320, 680, 400))  # marker visible only in the top-left tile cutting full_box

    def detect_with_fragment(frame):
        if frame.size == (1800, 1200):
            return [full_box]
        w, h = frame.size
        if w > 640 and h > 360 and frame.getpixel((640, 360)) == (220, 40, 40):
            return [(7, .60, [w - 80, 310, w - 1, 510])]
        return []

    merged, _, _ = slicing.scan(img_frag, detect_with_fragment, "fixed_sahi", {})
    assert len(merged) == 1 and merged[0][0] == 7


def test_peanut_sdnet_custom_modules_register_and_forward():
    import torch
    from pest_detection.peanut_sdnet import BiFPNConcat, EMAAttention, SPDConv, register_peanut_sdnet, wasserstein_nwd

    register_peanut_sdnet()
    x = torch.randn(1, 32, 32, 32)
    y = SPDConv(32, 64, k=3)(x)
    assert y.shape == (1, 64, 16, 16)
    z = BiFPNConcat(dimension=1, num_inputs=2)([y, y])
    assert z.shape == (1, 128, 16, 16)
    a = EMAAttention(128, factor=8)(z)
    assert a.shape == (1, 128, 16, 16)
    nwd = wasserstein_nwd(torch.tensor([[10.0, 10.0, 20.0, 20.0]]), torch.tensor([[10.0, 10.0, 20.0, 20.0]]))
    assert float(nwd.item()) == pytest.approx(1.0, abs=1e-4)


def test_uncertainty_and_hash():
    image = Image.new("RGB", (64, 64), "green")
    rows = [(0, .5, [0, 0, 10, 10]), (1, .49, [0, 0, 10, 10])]
    predictor = Mock(side_effect=[rows, rows, []])
    signals = slicing.uncertainty(image, rows, predictor)
    assert signals["marginUncertainty"] == .99
    assert signals["ttaDisagreement"] == .5
    assert len(signals["imagePhash"]) == 16
    assert int(signals["imagePhash"], 16) >= 0
    assert slicing.image_phash(image.resize((128, 128))) == signals["imagePhash"]


def test_upload_tiers_respect_class_limits(monkeypatch, client, tmp_path):
    checkpoint = tmp_path / "mock.pt"
    checkpoint.touch()
    monkeypatch.setenv("PEST_MODEL_PATH", str(checkpoint))
    monkeypatch.setenv("PEST_DEMO_MODE", "false")
    monkeypatch.setattr(api, "select_engine", lambda _: (None, "pytorch"))
    monkeypatch.setattr(api, "thresholds", lambda _: {0: .7, 1: .4})
    values = [(0, .55, [1, 1, 8, 8])] * 11 + [(1, .5, [2, 3, 7, 8])]
    monkeypatch.setattr(api, "predict", lambda model, engine, images: [values])
    png = BytesIO()
    Image.new("RGB", (16, 16)).save(png, "PNG")
    response = client.post("/pest/detect", files={"file": ("photo.png", png.getvalue())},
                           data={"slicing_mode": "standard"})
    assert response.status_code == 200
    report = response.json()
    assert report["tileCount"] == 1 and report["inferenceMs"] >= 0
    assert [row["tier"] for row in report["detections"]] == ["confirmed"]
    assert len(report["suspectedDetections"]) == 10
    assert all(row["tier"] == "suspected" for row in report["suspectedDetections"])
    assert report["uncertainty"]["ttaDisagreement"] is None


def test_threshold_curve_and_benchmark_matching():
    curve = Mock(curves_results=[None, ([.25, .45, .7], [[.4, .5, .9], [.6, .7, .8]])],
                 ap_class_index=[0, 1])
    assert optimal_thresholds(curve, [6, 1]) == {0: .7}
    box = [0, 0, 10, 10]
    truth = [[(0, box, True)]]
    predictions = [[dict(name=api.LABEL_MAP[0]["name"], bbox=box, confidence=.7, tier="confirmed")]]
    assert score(truth, predictions) == dict(mAP50=1, smallObjectRecall=1)


def test_engine_prefers_onnx_even_with_older_mtime_and_falls_back(tmp_path, monkeypatch):
    checkpoint = tmp_path / "model.pt"
    checkpoint.touch()
    artifact = checkpoint.with_suffix(".onnx")
    artifact.touch()
    monkeypatch.setattr(engine, "load_model", Mock(return_value="pt"))
    monkeypatch.setattr(engine, "load_onnx", Mock(return_value="onnx"))
    assert engine.select_engine(checkpoint) == ("onnx", "onnxruntime")
    engine.load_onnx.side_effect = ValueError
    assert engine.select_engine(checkpoint) == ("pt", "pytorch")
    engine.load_onnx.side_effect = None
    os.utime(artifact, (1, 1))
    assert engine.select_engine(checkpoint) == ("onnx", "onnxruntime")
    engine.load_onnx.reset_mock()
    monkeypatch.setenv("PEST_PREFER_ONNX", "false")
    assert engine.select_engine(checkpoint) == ("pt", "pytorch")
    engine.load_onnx.assert_not_called()


def test_saliency_clips_boxes_on_1047_pixel_image_edges():
    image = Image.new("RGB", (1047, 773), "green")
    boxes = [{"bbox": [-4, -3, 300, 220], "confidence": .9},
             {"bbox": [1010, 750, 1047, 773], "confidence": .9},
             {"bbox": [1020, 740, 1050, 780], "confidence": .9},
             {"bbox": [1100, 800, 1150, 850], "confidence": .9}]
    with Image.open(BytesIO(explain.heatmap_png(image, boxes))) as result:
        assert result.size == (960, 709)
        assert result.getchannel("A").getextrema()[1] > 0


def test_heic_upload_is_decoded_as_rgb():
    # 12×8 solid RGB image generated with pillow-heif. pi-heif only decodes HEIC in the service image.
    encoded = (
        "AAAAHGZ0eXBoZWljAAAAAG1pZjFoZWljbWlhZgAAAXxtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAA"
        "AAAAAAAAAAAAACJpbG9jAAAAAERAAAEAAQAAAAABoAABAAAAAAAAADIAAAAjaWluZgAAAAAAAQAAABVpbmZlAgAAAAABAABodmMx"
        "AAAAAA5waXRtAAAAAAABAAAA/GlwcnAAAADcaXBjbwAAAHVodmNDAQNwAAAAkAAAAAAAHvAA/P34+AAADwNgAAEAGEABDAH//wNw"
        "AAADAJAAAAMAAAMAHroCQGEAAQApQgEBA3AAAAMAkAAAAwAAAwAeoCCBBZbqrprm4CGgwIAAAAyAAAADAIRiAAEABkQBwXPBiQAA"
        "ABNjb2xybmNseAABAA0ABoAAAAAUaXNwZQAAAAAAAABAAAAAQAAAAChjbGFwAAAADAAAAAEAAAAIAAAAAf///8wAAAAC////yAAAA"
        "AIAAAAQcGl4aQAAAAADCAgIAAAAGGlwbWEAAAAAAAAAAQABBYECAwWEAAAAOm1kYXQAAAAuKAGvEyFiY0D4EPdn/+bSl/2aqPi7"
        "HpzshHTA0iCAm0BIk11QCxYQgId2pVbc+A=="
    )
    pytest.importorskip("pi_heif")
    image, _, image_format, _ = api.read_image(SimpleNamespace(file=BytesIO(base64.b64decode(encoded))))
    assert image.size == (12, 8) and image.mode == "RGB" and image_format == "jpg"


def test_bmp_upload_is_decoded_as_rgb():
    data = BytesIO()
    Image.new("RGB", (32, 24), "green").save(data, "BMP")
    data.seek(0)
    image, _, image_format, _ = api.read_image(SimpleNamespace(file=data))
    assert image.size == (32, 24) and image.mode == "RGB" and image_format == "jpg"


def test_large_leaf_image_is_rescaled_instead_of_rejected():
    data = BytesIO()
    Image.new("L", (8000, 6000), 128).save(data, "PNG")
    data.seek(0)
    image, _, image_format, _ = api.read_image(SimpleNamespace(file=data))
    assert image.mode == "RGB" and image_format == "png"
    assert image.width * image.height <= api.MAX_PIXELS
    assert image.width / image.height == pytest.approx(4 / 3, rel=.001)


def test_16bit_png_is_scaled_to_rgb():
    data = BytesIO()
    Image.fromarray(np.array([[0, 32768, 65535]], dtype=np.uint16)).save(data, "PNG")
    data.seek(0)
    image, _, _, _ = api.read_image(SimpleNamespace(file=data))
    assert np.asarray(image).tolist() == [[[0, 0, 0], [128, 128, 128], [255, 255, 255]]]


def test_explain_demo_returns_transparent_png(client):
    response = client.post("/pest/explain", data={"demo_sample": "rust"})
    assert response.status_code == 200
    assert response.headers["X-Explain-Method"] == "simulated-box-saliency"
    with Image.open(BytesIO(response.content)) as image:
        assert image.mode == "RGBA" and max(image.size) <= 960
        lo, hi = image.getchannel("A").getextrema()
        assert lo == 0 < hi


def test_geotiff_stress_zones_use_actual_pixel_area(tmp_path, monkeypatch, client):
    monkeypatch.setenv("PATROL_IMAGE_DIRECTORY", str(tmp_path))
    directory = tmp_path / "demo"
    directory.mkdir()
    red = np.full((20, 20), 40, np.uint8)
    nir = np.full_like(red, 100)
    nir[1:5, 1:5] = 40
    nir[1:4, 2:5] = 100
    with rasterio.open(directory / "stress.tif", "w", driver="GTiff", count=4, width=20, height=20,
                       dtype="uint8", crs="EPSG:32650", transform=from_origin(500000, 4000000, 1, 1)) as ds:
        ds.colorinterp = (ColorInterp.red, ColorInterp.green, ColorInterp.blue, ColorInterp.undefined)
        ds.write(np.stack((red, red, red, nir)))
    response = client.post("/pest/detect-geotiff", json={"tif_path": "demo/stress.tif"})
    assert response.status_code == 200
    zone, = response.json()["ndviStressZones"]
    assert zone["bbox"] == [1, 1, 5, 5]
    assert zone["geoLocation"] and zone["areaMu"] == pytest.approx(7*.0015, rel=.01)
    assert zone["meanNdvi"] == 0 and zone["needsGroundCheck"]
    real = tmp_path / "stress.tif"
    shutil.copyfile(directory / "stress.tif", real)
    checkpoint = tmp_path / "mock.pt"
    checkpoint.touch()
    monkeypatch.setenv("PEST_MODEL_PATH", str(checkpoint))
    # One confirmed box lies inside the bounding rectangle but outside the L-shaped stress zone.
    monkeypatch.setattr(api, "infer", lambda image, mode, priority: {"detections": [
        api.detection(api.LABEL_MAP[0], .9, [2, 1, 5, 3], image.size),
        api.detection(api.LABEL_MAP[0], .9, [1, 1, 2, 3], image.size),
    ]})
    real_response = client.post("/pest/detect-geotiff", json={"tif_path": real.name})
    assert real_response.status_code == 200, real_response.text
    real_zone, = real_response.json()["ndviStressZones"]
    assert real_zone["matchedDetectionCount"] == 1 and not real_zone["needsGroundCheck"]


@pytest.mark.parametrize("frames", [0.0, 0.5, float("nan")])
def test_video_decodes_variable_rate_webm_without_frame_count(monkeypatch, frames):
    timestamps = iter([0, 200, 1150, 1490, 2100])
    frame = np.zeros((24, 32, 3), dtype=np.uint8)
    stream = Mock()
    stream.isOpened.return_value = True
    stream.read.side_effect = [(True, frame)] * 5 + [(False, None)]
    props = {cv2.CAP_PROP_FPS: 4, cv2.CAP_PROP_FRAME_COUNT: frames,
             cv2.CAP_PROP_FRAME_WIDTH: 32, cv2.CAP_PROP_FRAME_HEIGHT: 24}
    stream.get.side_effect = lambda key: next(timestamps) if key == cv2.CAP_PROP_POS_MSEC else props[key]
    monkeypatch.setattr(video.cv2, "VideoCapture", lambda _: stream)
    duration, samples = video.sample_video(SimpleNamespace(filename="capture.webm", file=BytesIO(b"source")))
    assert duration == pytest.approx(2.35)
    assert [timestamp for timestamp, _ in samples] == pytest.approx([0, 1.15, 2.1])
    stream.set.assert_not_called()
    stream.release.assert_called_once()


def test_video_skips_failed_sample_and_avoids_final_frame(monkeypatch):
    stream = Mock()
    stream.isOpened.return_value = True
    stream.set.return_value = True
    stream.read.side_effect = [(False, None), (True, np.zeros((24, 32, 3), dtype=np.uint8))]
    props = {cv2.CAP_PROP_FPS: 5, cv2.CAP_PROP_FRAME_COUNT: 10, cv2.CAP_PROP_POS_MSEC: 0,
             cv2.CAP_PROP_FRAME_WIDTH: 32, cv2.CAP_PROP_FRAME_HEIGHT: 24}
    stream.get.side_effect = props.__getitem__
    monkeypatch.setattr(video.cv2, "VideoCapture", lambda _: stream)
    duration, samples = video.sample_video(SimpleNamespace(filename="capture.webm", file=BytesIO(b"source")))
    assert duration == 2 and len(samples) == 1
    assert [call.args[1] for call in stream.set.call_args_list] == [0, 8]


def test_video_samples_real_mp4_and_summarizes_mocked_boxes(tmp_path, monkeypatch, client):
    path = tmp_path / "test.mp4"
    writer = cv2.VideoWriter(str(path), cv2.VideoWriter_fourcc(*"mp4v"), 8, (64, 64))
    assert writer.isOpened()
    try:
        for i in range(24):
            writer.write(np.full((64, 64, 3), i*10, dtype=np.uint8))
    finally:
        writer.release()
    weights = tmp_path / "weights.pt"
    weights.touch()
    monkeypatch.setenv("PEST_MODEL_PATH", str(weights))
    monkeypatch.setattr(api, "select_engine", lambda _: (None, "pytorch"))
    monkeypatch.setattr(api, "predict", lambda model, engine, images:
                        [[(1, .9, [4, 4, 20, 16])] if np.asarray(image).mean() > 10 else [] for image in images])
    with path.open("rb") as stream:
        response = client.post("/pest/detect-video", files={"file": ("test.mp4", stream, "video/mp4")})
    assert response.status_code == 200, response.text
    data = response.json()
    assert data["durationSec"] == 3 and data["sampledFrames"] == 3 and data["affectedFrames"] == 2
    assert data["infectionRate"] == pytest.approx(2/3, abs=1e-4)
    assert data["classSummary"][0]["instances"] == 2
    assert len(data["keyFrames"]) == 2 and data["imageBase64"] and data["detections"]


def test_real_export_and_explain_with_readonly_source_weights(tmp_path, monkeypatch, client):
    source = os.getenv("PEST_TEST_WEIGHTS")
    if not source:
        pytest.skip("Set PEST_TEST_WEIGHTS to a dedicated peanut checkpoint")
    checkpoint = tmp_path / Path(source).name
    shutil.copyfile(source, checkpoint)
    monkeypatch.setenv("PEST_MODEL_PATH", str(checkpoint))
    monkeypatch.setenv("PEST_DEMO_MODE", "false")
    monkeypatch.setenv("PEST_PREFER_ONNX", "true")
    image, _ = api.demo_image("leaf_spot")
    pixels = BytesIO()
    image.save(pixels, "PNG")
    data = pixels.getvalue()
    artifact, timings = export_checkpoint(checkpoint, image, repeats=2)
    assert artifact.stat().st_size > 0 and min(timings.values()) > 0
    print("Measured CPU milliseconds:", timings)
    assert client.get("/pest/model-status").json()["onnxReady"]
    for prefer, expected, method in (("true", "onnxruntime", "box-saliency"), ("false", "pytorch", "eigen-cam")):
        monkeypatch.setenv("PEST_PREFER_ONNX", prefer)
        response = client.post("/pest/detect", files={"file": ("pest.png", data)})
        assert response.status_code == 200, response.text
        result = response.json()
        assert result["engine"] == expected and result["inferenceMs"] > 0 and result["tileCount"] == 1
        explanation = client.post("/pest/explain", files={"file": ("pest.png", data)})
        assert explanation.status_code == 200
        assert explanation.headers["X-Explain-Method"] == method
