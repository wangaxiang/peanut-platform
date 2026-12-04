"""Fine-tune YOLOv8 and publish the validated best checkpoint."""
import argparse
import csv
from datetime import datetime, timezone
import gc
from pathlib import Path
import shutil
import sys
from tempfile import NamedTemporaryFile

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.training.evaluate import WEIGHTS, evaluate, resolved_dataset, write_metrics


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--base", choices=("yolov8s.pt", "yolov8n.pt"), default="yolov8s.pt")
    parser.add_argument("--imgsz", type=int, default=640)
    parser.add_argument("--batch", type=int, default=8)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--epochs", type=int, default=100)
    parser.add_argument("--patience", type=int, default=20)
    parser.add_argument("--device", default="0")
    parser.add_argument("--project", type=Path, default=Path("runs"))
    args = parser.parse_args()

    import torch
    from ultralytics import YOLO

    with resolved_dataset(args.data) as (config, counts):
        batch = args.batch
        while True:
            model = YOLO(args.base, task="detect")
            try:
                model.train(data=str(config), project=str(args.project.resolve()), name="peanut_pest", device=args.device,
                            imgsz=args.imgsz, batch=batch, workers=args.workers, amp=True, epochs=args.epochs,
                            patience=args.patience, cos_lr=True, mosaic=1.0, close_mosaic=15, hsv_h=0.015,
                            hsv_s=0.6, hsv_v=0.4, fliplr=0.5, degrees=10.0)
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

    WEIGHTS.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=WEIGHTS.parent, delete=False) as file:
        temporary = Path(file.name)
    try:
        shutil.copyfile(best, temporary)
        temporary.replace(WEIGHTS)
        write_metrics(WEIGHTS.with_suffix(".metrics.json"), metrics)
    finally:
        temporary.unlink(missing_ok=True)
    print(f"Published {WEIGHTS} and {WEIGHTS.with_suffix('.metrics.json')}")


if __name__ == "__main__":
    main()
