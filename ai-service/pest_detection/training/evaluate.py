"""Evaluate YOLOv8 on the validation split and write a metrics card."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
import sys
from tempfile import NamedTemporaryFile, TemporaryDirectory

import yaml

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.catalog import LABEL_MAP
from pest_detection.metrics import PestMetrics
from pest_detection.training.prepare_dataset import EXTENSIONS

WEIGHTS = Path(__file__).resolve().parents[2] / "weights" / "peanut_pest_v8.pt"
NAMES = {i: label["name"] for i, label in LABEL_MAP.items()}


@contextmanager
def resolved_dataset(source):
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
    if not counts.get("train") or not counts.get("val"):
        raise ValueError("Train and validation image directories must be nonempty")
    train, val = Path(data["train"]), Path(data["val"])
    if train.is_relative_to(val) or val.is_relative_to(train):
        raise ValueError("Training and validation directories must be disjoint")
    with TemporaryDirectory(prefix="peanut-yolo-") as directory:
        config = Path(directory) / "peanut_pest.yaml"
        config.write_text(yaml.safe_dump(data, allow_unicode=True), encoding="utf-8")
        yield config, counts


def evaluate(weights, config, counts, *, model_arch, trained_at, epochs, imgsz, batch, workers, device):
    from ultralytics import YOLO

    model = YOLO(str(weights), task="detect")
    if set(model.names) != set(NAMES) or any(
            model.names[i] not in {name, LABEL_MAP[i]["key"]} for i, name in NAMES.items()):
        raise ValueError("Weight classes do not match the eight peanut pest classes")
    result = model.val(data=str(config), split="val", imgsz=imgsz, batch=batch, workers=workers, device=device)
    metrics = result.box
    ap50 = {int(category): float(value) for category, value in zip(metrics.ap_class_index, metrics.ap50, strict=True)}
    return PestMetrics(modelArch=model_arch, trainedAt=trained_at, imgsz=imgsz, epochs=epochs,
                       mAP50=float(metrics.map50), mAP50_95=float(metrics.map),
                       precision=float(metrics.mp), recall=float(metrics.mr),
                       datasetSummary={"trainImages": counts["train"], "valImages": counts["val"]},
                       perClass=[{"name": name, "ap50": ap50.get(i)} for i, name in NAMES.items()])


def write_metrics(path, metrics):
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
    try:
        temporary.write_text(metrics.model_dump_json(indent=2) + "\n", encoding="utf-8")
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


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
    args = parser.parse_args()
    if not args.weights.is_file():
        parser.error("The specified fine-tuned weights file does not exist")
    with resolved_dataset(args.data) as (config, counts):
        metrics = evaluate(args.weights.resolve(), config, counts, model_arch=args.model_arch,
                           trained_at=datetime.fromtimestamp(args.weights.stat().st_mtime, timezone.utc),
                           epochs=args.epochs, imgsz=args.imgsz, batch=args.batch, workers=args.workers, device=args.device)
    write_metrics(args.output, metrics)
    print(args.output.resolve())


if __name__ == "__main__":
    main()
