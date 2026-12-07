"""Compare three slicing policies on the same labeled holdout split."""
import argparse
import json
from pathlib import Path
from statistics import mean
import sys

import numpy as np
from PIL import Image, ImageOps

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.api import infer
from pest_detection.catalog import LABEL_MAP
from pest_detection.metrics import atomic_json, read_metrics
from pest_detection.slicing import iou
from pest_detection.training.evaluate import resolved_dataset
from pest_detection.training.prepare_dataset import EXTENSIONS
import yaml

MODES = ("standard", "fixed_sahi", "adaptive")
NAMES = {label["name"]: index for index, label in LABEL_MAP.items()}


def targets(file, size):
    width, height = size
    index = max(i for i, part in enumerate(file.parts[:-1]) if part == "images")
    label = Path(*file.parts[:index], "labels", *file.parts[index+1:]).with_suffix(".txt")
    if not label.is_file():
        raise ValueError(f"Missing test annotation (use an empty file for verified negatives): {label}")
    rows = []
    for line in label.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        cls, x, y, w, h = map(float, line.split())
        if (cls not in LABEL_MAP or w <= 0 or h <= 0 or
                not all(-1e-6 <= n <= 1 + 1e-6 for n in (x-w/2, y-h/2, x+w/2, y+h/2))):
            raise ValueError(f"Invalid YOLO annotation in {label}")
        rows.append((int(cls), [(x-w/2)*width, (y-h/2)*height, (x+w/2)*width, (y+h/2)*height], w*h < .01))
    return rows


def score(truth, predictions):
    aps, tiny_total, tiny_found = [], 0, 0
    for category in LABEL_MAP:
        objects = [[(box, tiny) for cls, box, tiny in rows if cls == category] for rows in truth]
        total = sum(map(len, objects))
        if not total:
            continue
        tiny_total += sum(tiny for rows in objects for _, tiny in rows)
        matched = [set() for _ in objects]
        ranked = sorted(((row["confidence"], i, row) for i, rows in enumerate(predictions)
                         for row in rows if NAMES[row["name"]] == category), key=lambda item: -item[0])
        flags = []
        for _, i, row in ranked:
            overlap, j = max(((iou(row["bbox"], box), j) for j, (box, _) in enumerate(objects[i])
                              if j not in matched[i]), default=(0, -1))
            hit = overlap >= .5
            flags.append(hit)
            if hit:
                matched[i].add(j)
                if objects[i][j][1] and row["tier"] == "confirmed":
                    tiny_found += 1
        tp = np.cumsum(flags)
        precision = tp / np.arange(1, len(flags)+1)
        recall = tp / total
        aps.append(float(np.mean([precision[recall >= r].max(initial=0) for r in np.linspace(0, 1, 101)])))
    return dict(mAP50=round(mean(aps), 5) if aps else None,
                smallObjectRecall=round(tiny_found/tiny_total, 5) if tiny_total else None)


def benchmark(files, weights):
    truth = []
    outputs = {mode: [] for mode in MODES}
    for index, file in enumerate(files, 1):
        with Image.open(file) as source:
            image = ImageOps.exif_transpose(source).convert("RGB")
        truth.append(targets(file, image.size))
        for mode in MODES:
            outputs[mode].append(infer(image, mode, tta=False, path=weights, include_uncertainty=False, suspected_limit=None))
        if index % 25 == 0 or index == len(files):
            print(f"Benchmarked {index}/{len(files)} images", file=sys.stderr, flush=True)
    report = {}
    for mode, rows in outputs.items():
        picks = [row["detections"] + row["suspectedDetections"] for row in rows]
        # AP must include all exported candidates, while recall reflects the confirmed operating point.
        entry = score(truth, picks)
        entry["smallObjectRecall"] = score(truth, [row["detections"] for row in rows])["smallObjectRecall"]
        report[mode] = dict(entry, avgLatencyMs=round(mean(row["inferenceMs"] for row in rows), 1),
                            avgTileCount=round(mean(row["tileCount"] for row in rows), 2), imageCount=len(truth),
                            engines=sorted({row["engine"] for row in rows}))
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--weights", type=Path, required=True)
    parser.add_argument("--write-metrics", action="store_true")
    args = parser.parse_args()
    weights = args.weights.resolve()
    if not weights.is_file():
        parser.error("Provide existing peanut weights")
    with resolved_dataset(args.data, required_splits=("test",)) as (config, _):
        data = yaml.safe_load(config.read_text(encoding="utf-8"))
        files = sorted(file for file in Path(data["test"]).rglob("*") if file.is_file() and file.suffix.lower() in EXTENSIONS)
        report = benchmark(files, weights)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.write_metrics:
        metrics = read_metrics(weights)
        if metrics is None:
            parser.error("A valid metrics card is required for write-back")
        metrics["slicingBenchmark"] = report
        atomic_json(weights.with_suffix(".metrics.json"), json.dumps(metrics, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
