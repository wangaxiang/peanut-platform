"""Export a dedicated checkpoint and time both CPU engines on the same image."""
import argparse
from pathlib import Path
from statistics import mean
import sys
from tempfile import TemporaryDirectory
from time import perf_counter
import shutil

from PIL import Image, ImageOps

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.engine import load_model, load_onnx, predict


def export_checkpoint(weights, image, repeats=10):
    if weights.suffix.lower() != ".pt" or not weights.is_file() or repeats < 1:
        raise ValueError("Provide an existing .pt file and at least one timed run")
    weights = weights.resolve()
    target = weights.with_suffix(".onnx")
    with TemporaryDirectory(dir=weights.parent, prefix="peanut-onnx-") as directory:
        staged = Path(directory) / weights.name
        shutil.copyfile(weights, staged)
        model = load_model(staged, staged.stat().st_mtime_ns)
        model.to("cpu")
        artifact = Path(model.export(format="onnx", imgsz=640, batch=1, dynamic=False,
                                    simplify=False, nms=False, device="cpu"))
        runtime = load_onnx(artifact, artifact.stat().st_mtime_ns)
        durations = {}
        for name, predictor in (("pytorch", model), ("onnxruntime", runtime)):
            predict(predictor, name, [image])
            times = []
            for _ in range(repeats):
                start = perf_counter()
                predict(predictor, name, [image])
                times.append((perf_counter() - start)*1000)
            durations[name] = round(mean(times), 1)
        # Drop runtime references before moving the staged artifact on Windows.
        load_model.cache_clear()
        load_onnx.cache_clear()
        artifact.replace(target)
    return target, durations


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--weights", type=Path, required=True)
    parser.add_argument("--image", type=Path, help="Image used for latency comparison")
    parser.add_argument("--repeats", type=int, default=10)
    args = parser.parse_args()
    if args.image:
        with Image.open(args.image) as source:
            image = ImageOps.exif_transpose(source).convert("RGB")
    else:
        image = Image.new("RGB", (640, 640), (110, 130, 85))
    target, timings = export_checkpoint(args.weights, image, args.repeats)
    print(f"{target}: ONNX Runtime {timings['onnxruntime']:.1f} ms, PyTorch {timings['pytorch']:.1f} ms")


if __name__ == "__main__":
    main()
