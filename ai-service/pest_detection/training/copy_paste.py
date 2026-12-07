"""Bounding-box copy-paste for the prepared detection-only dataset."""
from pathlib import Path
from random import Random
from tempfile import TemporaryDirectory
from contextlib import contextmanager

from PIL import Image, ImageOps
import yaml

from pest_detection.training.prepare_dataset import EXTENSIONS


@contextmanager
def augmented_dataset(config, probability):
    if probability == 0:
        yield config
        return
    data = yaml.safe_load(config.read_text(encoding="utf-8"))
    source = Path(data["train"])
    rng = Random(42)
    files = sorted(p for p in source.rglob("*") if p.is_file() and p.suffix.lower() in EXTENSIONS)
    with TemporaryDirectory(prefix="peanut-copy-paste-") as directory:
        root = Path(directory)
        images, labels = root / "images", root / "labels"
        images.mkdir()
        labels.mkdir()
        augmented = []
        for index, file in enumerate(files):
            label = source.parents[1] / "labels" / source.name / file.relative_to(source).with_suffix(".txt")
            if rng.random() >= probability or not label.is_file():
                continue
            rows = [tuple(map(float, line.split())) for line in label.read_text(encoding="utf-8-sig").splitlines() if line.strip()]
            if not rows:
                continue
            cls, x, y, w, h = rng.choice(rows)
            dst = 1 - x
            if any(abs(dst - bx) < (w+bw)/2 and abs(y-by) < (h+bh)/2 for _, bx, by, bw, bh in rows):
                continue
            with Image.open(file) as source_image:
                image = ImageOps.exif_transpose(source_image).convert("RGB")
            width, height = image.size
            left, top, right, bottom = (round((x-w/2)*width), round((y-h/2)*height),
                                        round((x+w/2)*width), round((y+h/2)*height))
            if right <= left or bottom <= top:
                continue
            image.paste(ImageOps.mirror(image.crop((left, top, right, bottom))), (width-right, top))
            path = images / f"{index}.png"
            image.save(path)
            extra = f"{int(cls)} {dst:.6f} {y:.6f} {w:.6f} {h:.6f}\n"
            (labels / f"{index}.txt").write_text(label.read_text(encoding="utf-8-sig").rstrip()+"\n"+extra,
                                                encoding="utf-8")
            augmented.append(path)
        if not augmented:
            yield config
            return
        manifest = root / "train.txt"
        manifest.write_text("\n".join(str(path) for path in files + augmented), encoding="utf-8")
        data["train"] = str(manifest)
        generated = root / "peanut_pest.yaml"
        generated.write_text(yaml.safe_dump(data, allow_unicode=True), encoding="utf-8")
        yield generated
