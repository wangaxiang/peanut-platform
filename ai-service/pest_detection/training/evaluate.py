"""Evaluate YOLOv8 on the validation split and write a metrics card."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

import yaml

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.catalog import LABEL_MAP
from pest_detection.metrics import PestMetrics, append_history, atomic_json
from pest_detection.training.prepare_dataset import EXTENSIONS

WEIGHTS = Path(__file__).resolve().parents[2] / "weights" / "peanut_pest_v8.pt"
NAMES = {i: label["name"] for i, label in LABEL_MAP.items()}


@contextmanager
def resolved_dataset(source, required_splits=("train", "val")):
    data = yaml.safe_load(source.read_text(encoding="utf-8-sig"))
    names = data["names"]
    if isinstance(names, list):
        names = dict(enumerate(names))
    if names != NAMES:
        raise ValueError("Dataset labels do not match the eight peanut pest classes")
    root = (source.resolve().parent / data.get("path", ".")).resolve()
    data["path"] = str(root)
    counts = {}
    for key in ("train", "val", "test"):
        if data.get(key) is None:
            continue
        directory = (root / data[key]).resolve()
        if not directory.is_dir():
            raise ValueError(f"{key} must be a prepared images directory: {directory}")
        counts[key] = sum(file.is_file() and file.suffix.lower() in EXTENSIONS for file in directory.rglob("*"))
        data[key] = str(directory)
    if any(not counts.get(split) for split in required_splits):
        raise ValueError("Required dataset splits must contain images: " + ", ".join(required_splits))
    directories = [Path(data[key]) for key in counts]
    for i, directory in enumerate(directories):
        if any(directory.is_relative_to(other) or other.is_relative_to(directory) for other in directories[i+1:]):
            raise ValueError("Dataset split directories must be disjoint")
    with TemporaryDirectory(prefix="peanut-yolo-") as directory:
        config = Path(directory) / "peanut_pest.yaml"
        config.write_text(yaml.safe_dump(data, allow_unicode=True), encoding="utf-8")
        yield config, counts


def optimal_thresholds(metrics, counts):
    curves = getattr(metrics, "curves_results", [])
    if len(curves) < 2:
        return {}
    confidence, f1, *_ = curves[1]
    confidence, f1 = np.asarray(confidence), np.asarray(f1)
    valid = (confidence >= .25) & (confidence <= .95)
    selected = {}
    for position, category in enumerate(metrics.ap_class_index):
        if category >= len(counts) or counts[category] < 5 or not valid.any():
            continue
        values = f1[position, valid]
        if values.max() <= 0:
            continue
        tied = confidence[valid][values == values.max()]
        selected[int(category)] = round(float(tied[np.argmin(abs(tied - .45))]), 4)
    return selected


def evaluate(weights, config, counts, *, model_arch, trained_at, epochs, imgsz, batch, workers, device):
    from ultralytics import YOLO

    model = YOLO(str(weights), task="detect")
    if set(model.names) != set(NAMES) or any(
            model.names[i] not in {name, LABEL_MAP[i]["key"]} for i, name in NAMES.items()):
        raise ValueError("Weight classes do not match the eight peanut pest classes")
    result = model.val(data=str(config), split="val", imgsz=imgsz, batch=batch, workers=workers, device=device)
    metrics = result.box
    ap50 = {int(category): float(value) for category, value in zip(metrics.ap_class_index, metrics.ap50, strict=True)}
    optimal = optimal_thresholds(metrics, getattr(result, "nt_per_class", []))
    return PestMetrics(modelArch=model_arch, trainedAt=trained_at, imgsz=imgsz, epochs=epochs,
                       mAP50=float(metrics.map50), mAP50_95=float(metrics.map),
                       precision=float(metrics.mp), recall=float(metrics.mr),
                       datasetSummary={"trainImages": counts["train"], "valImages": counts["val"]},
                       perClass=[{"name": name, "ap50": ap50.get(i), "optimalConf": optimal.get(i, .45)} for i, name in NAMES.items()])


def write_metrics(path, metrics):
    atomic_json(path, metrics.model_dump_json(indent=2, exclude_unset=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--weights", type=Path, default=WEIGHTS)
    parser.add_argument("--output", type=Path, default=WEIGHTS.with_suffix(".metrics.json"))
    parser.add_argument("--model-arch", required=True)
    parser.add_argument("--epochs", type=int, required=True, help="Number of completed training epochs")
    parser.add_argument("--imgsz", type=int, default=640)
    parser.add_argument("--batch", type=int, default=4)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--device", default="0")
    parser.add_argument("--publish-min-map50", type=float, help="Minimum measured AP50 required to append a history entry")
    parser.add_argument("--notes", default="")
    args = parser.parse_args()
    if args.publish_min_map50 is not None and not 0 <= args.publish_min_map50 <= 1:
        parser.error("--publish-min-map50 must be between 0 and 1")
    if not args.weights.is_file():
        parser.error("The specified fine-tuned weights file does not exist")
    with resolved_dataset(args.data) as (config, counts):
        metrics = evaluate(args.weights.resolve(), config, counts, model_arch=args.model_arch,
                           trained_at=datetime.fromtimestamp(args.weights.stat().st_mtime, timezone.utc),
                           epochs=args.epochs, imgsz=args.imgsz, batch=args.batch, workers=args.workers, device=args.device)
    if args.publish_min_map50 is not None and metrics.mAP50 < args.publish_min_map50:
        parser.error("Measured mAP50 did not pass the publication gate")
    write_metrics(args.output, metrics)
    if args.publish_min_map50 is not None:
        append_history(args.weights, metrics, args.notes)
    print(args.output.resolve())


if __name__ == "__main__":
    main()
