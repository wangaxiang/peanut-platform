"""Prepare an eight-class YOLO detection dataset from an annotated image pool."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import random
import shutil
import sys

from PIL import Image

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.catalog import LABEL_MAP

TEMPLATE = Path(__file__).with_name("peanut_pest.yaml")
EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp"}
SPLITS = ("train", "val", "test")
ALIASES = {
    "early_leaf_spot": 0, "late_leaf_spot": 0, "yebanbing": 0,
    "xiubing": 1, "root_rot": 2, "jingfubing": 2,
    "white_mold": 3, "baijuanbing": 3, "aphids": 4, "yachong": 4,
    "red_spider": 5, "hongzhizhu": 5, "white_grub": 6, "qicao": 6,
    "cotton_bollworm": 7, "mianlingchong": 7,
}
for class_id, label in LABEL_MAP.items():
    ALIASES[label["key"]] = class_id
    ALIASES[label["name"]] = class_id


def normalized_name(name):
    return "_".join(name.strip().lower().replace("-", " ").replace("_", " ").split())


def class_lookup(aliases, classes):
    mapping = ALIASES.copy()
    if aliases:
        values = json.loads(aliases.read_text(encoding="utf-8-sig"))
        if not isinstance(values, dict):
            raise ValueError("The aliases file must contain a JSON object")
        for name, target in values.items():
            value = ALIASES.get(normalized_name(target)) if isinstance(target, str) else target
            if type(value) is not int or value not in LABEL_MAP:
                raise ValueError(f"Invalid target class for {name}: {target}")
            mapping[normalized_name(name)] = value
    if classes:
        for index, name in enumerate(classes.read_text(encoding="utf-8-sig").splitlines()):
            value = mapping.get(normalized_name(name))
            if value is not None:
                mapping.setdefault(str(index), value)
    return mapping


def clean_label(text, mapping):
    rows = []
    rejected = 0
    for line in text.splitlines():
        if not line.strip():
            continue
        fields = line.split()
        category = mapping.get(normalized_name(" ".join(fields[:-4])))
        try:
            x, y, w, h = map(float, fields[-4:])
        except ValueError:
            rejected += 1
            continue
        # Allow only the rounding tolerance of a six-decimal YOLO center and size.
        if category is None or not all(math.isfinite(v) and 0 <= v <= 1 for v in (x, y, w, h)) or (
                w <= 0 or h <= 0 or min(x-w/2, y-h/2) < -.00000075 or max(x+w/2, y+h/2) > 1.00000075):
            rejected += 1
            continue
        left, right = max(0, x-w/2), min(1, x+w/2)
        top, bottom = max(0, y-h/2), min(1, y+h/2)
        rows.append((category, f"{category} {(left+right)/2:.10g} {(top+bottom)/2:.10g} "
                               f"{right-left:.10g} {bottom-top:.10g}"))
    return list(dict.fromkeys(rows)), rejected


def split_samples(samples, seed):
    """Allocate rare labels first within fixed image quotas, including backgrounds."""
    if len(samples) < 3:
        raise ValueError("At least three readable, explicitly annotated images are required")
    holdout = max(1, round(len(samples) / 10))
    capacity = {"train": len(samples) - 2 * holdout, "val": holdout, "test": holdout}
    groups = {name: [] for name in SPLITS}
    used = {name: Counter() for name in SPLITS}
    frequency = Counter(category for sample in samples for category in sample[2])
    targets = {}
    for category, count in frequency.items():
        quota = {name: int(count >= 3) for name in SPLITS}
        for _ in range(count - sum(quota.values())):
            split = max(SPLITS, key=lambda name: count*capacity[name]/len(samples) - quota[name])
            quota[split] += 1
        targets[category] = quota
    ordered = list(samples)
    random.Random(seed).shuffle(ordered)
    ordered.sort(key=lambda sample: min(frequency[c] for c in sample[2]))
    for sample in ordered:
        rarest = min(sample[2], key=lambda category: (frequency[category], category))

        def score(name):
            return (targets[rarest][name] - used[name][rarest],
                    sum(targets[c][name] - used[name][c] for c in sample[2]),
                    capacity[name] - len(groups[name]))

        name = max((name for name in SPLITS if len(groups[name]) < capacity[name]), key=score)
        groups[name].append(sample)
        used[name].update(sample[2])
    return groups, used


def prepare(images, labels, output, aliases=None, classes=None, seed=42):
    if not images.is_dir() or not labels.is_dir():
        raise ValueError("Image and label directories must already exist")
    if output.exists():
        raise FileExistsError(f"Choose a new output directory: {output}")
    mapping = class_lookup(aliases, classes)
    samples, stems = [], set()
    bad_images = missing_labels = bad_boxes = 0
    for image_path in sorted(images.rglob("*")):
        if image_path.suffix.lower() not in EXTENSIONS or not image_path.is_file():
            continue
        label_path = labels / image_path.relative_to(images).with_suffix(".txt")
        if not label_path.is_file():
            missing_labels += 1
            continue
        try:
            with Image.open(image_path) as image:
                image.load()
        except (OSError, Image.DecompressionBombError):
            bad_images += 1
            continue
        text = label_path.read_text(encoding="utf-8-sig")
        rows, rejected = clean_label(text, mapping)
        bad_boxes += rejected
        if not rows and text.strip():
            continue  # All annotations failed validation, so this is not background.
        stem = image_path.stem.casefold()
        if stem in stems:
            raise ValueError(f"Duplicate image stem {image_path.stem}; rename the matching image and label")
        stems.add(stem)
        samples.append((image_path, rows, {category for category, _ in rows} or {-1}))
    groups, counts = split_samples(samples, seed)
    output.mkdir(parents=True)
    for name, group in groups.items():
        (output / "images" / name).mkdir(parents=True)
        (output / "labels" / name).mkdir(parents=True)
        for image_path, rows, _ in group:
            shutil.copyfile(image_path, output / "images" / name / image_path.name)
            text = "".join(row + "\n" for _, row in rows)
            (output / "labels" / name / (image_path.stem + ".txt")).write_text(text, encoding="utf-8")
    shutil.copyfile(TEMPLATE, output / TEMPLATE.name)
    print(f"图片数 train/val/test: {' / '.join(str(len(groups[name])) for name in SPLITS)}")
    print(f"损坏图片 {bad_images}，缺标注图片 {missing_labels}，非法或未映射框 {bad_boxes}")
    print("类别（图片数）\ttrain\tval\ttest")
    for category in (*LABEL_MAP, -1):
        name = "背景" if category == -1 else LABEL_MAP[category]["name"]
        print(name + "\t" + "\t".join(str(counts[split][category]) for split in SPLITS))
    return groups


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--images", type=Path, required=True)
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--aliases", type=Path, help="JSON mapping from source name or ID to target ID or alias")
    parser.add_argument("--classes", type=Path, help="Source classes.txt in source ID order")
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()
    prepare(args.images, args.labels, args.output, args.aliases, args.classes, args.seed)


if __name__ == "__main__":
    main()
