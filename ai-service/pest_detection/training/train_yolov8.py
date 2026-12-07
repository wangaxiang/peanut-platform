"""Fine-tune YOLOv8 and publish the validated best checkpoint."""
import argparse
import csv
from datetime import datetime, timezone
import gc
from pathlib import Path
import shutil
import sys
from tempfile import TemporaryDirectory

from PIL import Image, ImageOps
import yaml

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.training.evaluate import WEIGHTS, EXTENSIONS, evaluate, resolved_dataset, write_metrics
from pest_detection.training.copy_paste import augmented_dataset
from pest_detection.training.export_onnx import export_checkpoint
from pest_detection.metrics import append_history


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--base", choices=("yolov8s.pt", "yolov8n.pt", "yolo11s.pt", "yolo11n.pt"), default="yolov8s.pt")
    parser.add_argument("--imgsz", type=int, default=640)
    parser.add_argument("--batch", type=int, default=8)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--epochs", type=int, default=100)
    parser.add_argument("--patience", type=int, default=20)
    parser.add_argument("--device", default="0")
    parser.add_argument("--project", type=Path, default=Path("runs"))
    parser.add_argument("--copy-paste", type=float, default=.15)
    parser.add_argument("--multi-scale", action="store_true")
    parser.add_argument("--notes", default="")
    args = parser.parse_args()
    if not 0 <= args.copy_paste <= 1:
        parser.error("--copy-paste must be between 0 and 1")

    import torch
    from ultralytics import YOLO

    with resolved_dataset(args.data) as (config, counts), augmented_dataset(config, args.copy_paste) as train_config:
        batch = args.batch
        while True:
            model = YOLO(args.base, task="detect")
            try:
                model.train(data=str(train_config), project=str(args.project.resolve()), name="peanut_pest", device=args.device,
                            imgsz=args.imgsz, batch=batch, workers=args.workers, amp=True, epochs=args.epochs,
                            patience=args.patience, cos_lr=True, mosaic=1.0, close_mosaic=15, hsv_h=0.015,
                            hsv_s=0.6, hsv_v=0.4, fliplr=0.5, degrees=10.0,
                            multi_scale=.25 if args.multi_scale else 0.0)
                best = Path(model.trainer.best)
                batch = int(model.trainer.batch_size)
                break
            except torch.cuda.OutOfMemoryError:
                if batch <= 1:
                    raise
                batch = max(1, batch // 2)
                print(f"CUDA 显存不足，释放资源后以 batch={batch} 重试。", file=sys.stderr)
            finally:
                del model
                gc.collect()
                if torch.cuda.is_available():
                    torch.cuda.empty_cache()
        if not best.is_file():
            raise FileNotFoundError(f"Training did not produce {best}")
        with (best.parent.parent / "results.csv").open(newline="", encoding="utf-8") as history:
            epochs = sum(1 for _ in csv.DictReader(history))
        metrics = evaluate(best, config, counts, model_arch=Path(args.base).stem,
                           trained_at=datetime.fromtimestamp(best.stat().st_mtime, timezone.utc), epochs=epochs,
                           imgsz=args.imgsz, batch=min(batch, 4), workers=args.workers, device=args.device)

        val = Path(yaml.safe_load(config.read_text(encoding="utf-8"))["val"])
        sample = min(file for file in val.rglob("*") if file.is_file() and file.suffix.lower() in EXTENSIONS)
        with Image.open(sample) as source:
            image = ImageOps.exif_transpose(source).convert("RGB")
        publish(best, metrics, image, args.notes)


def publish(best, metrics, image, notes):
    WEIGHTS.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=WEIGHTS.parent, prefix="peanut-publish-") as directory:
        staged = Path(directory) / WEIGHTS.name
        shutil.copyfile(best, staged)
        artifact, times = export_checkpoint(staged, image)
        metrics = metrics.model_copy(update={"onnxSizeMb": round(artifact.stat().st_size / 1024**2, 4),
                                             "avgLatencyMs": times["onnxruntime"]})
        # Invalidate the previous ONNX before promoting the associated checkpoint.
        staged.touch()
        staged.replace(WEIGHTS)
        artifact.touch()
        artifact.replace(WEIGHTS.with_suffix(".onnx"))
        write_metrics(WEIGHTS.with_suffix(".metrics.json"), metrics)
        append_history(WEIGHTS, metrics, notes)
        print(f"CPU latency: ONNX Runtime {times['onnxruntime']:.1f} ms, PyTorch {times['pytorch']:.1f} ms")
    print(f"Published {WEIGHTS} and {WEIGHTS.with_suffix('.metrics.json')}")


if __name__ == "__main__":
    main()
