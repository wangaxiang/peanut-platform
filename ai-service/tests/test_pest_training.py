from contextlib import nullcontext
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from PIL import Image

from pest_detection.training.prepare_dataset import class_lookup, clean_label, prepare
from pest_detection.training import train_yolov8
from pest_detection.training.evaluate import NAMES, evaluate, resolved_dataset


class PreparePestDatasetTest(unittest.TestCase):
    def test_source_id_aliases_invalid_boxes_and_verified_negatives(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            images, labels = root / "images", root / "labels"
            images.mkdir()
            labels.mkdir()
            classes = root / "classes.txt"
            classes.write_text("white_mold\nunknown\nlate_leaf_spot\n", encoding="utf-8")
            aliases = root / "alias.json"
            aliases.write_text(json.dumps({"6": "cotton_bollworm"}), encoding="utf-8")
            mapping = class_lookup(aliases, classes)
            rows, rejected = clean_label("0 .5 .5 .2 .4\n2 .5 .5 .1 .1\n6 .3 .5 .1 .1\n"
                                          "1 .5 .5 .2 .2\n2 .01 .5 .5 .2\n7 nan .5 .1 .1\n", mapping)
            self.assertEqual([category for category, _ in rows], [3, 0, 7])
            self.assertEqual(rejected, 3)
            for i in range(11):
                Image.new("RGB", (12, 12), (i, i, i)).save(images / f"{i}.jpg")
                if i < 5:
                    text = "0 .5 .5 .25 .25\n"
                elif i < 9:
                    text = "2 .40 .50 .12 .2\n"
                elif i == 9:
                    text = ""
                else:
                    text = "2 .8 .7 .9 .8"
                (labels / f"{i}.txt").write_text(text, encoding="utf-8")
            (images / "corrupt.png").touch()
            (labels / "corrupt.txt").touch()
            Image.new("RGB", (12, 12)).save(images / "missing.jpg")
            output = root / "prepared"
            groups = prepare(images, labels, output, aliases=aliases, classes=classes)
            self.assertEqual([len(groups[k]) for k in ("train", "val", "test")], [8, 1, 1])
            paths = list((output / "labels").rglob("*.txt"))
            self.assertEqual(sum(path.read_bytes() == b"" for path in paths), 1)
            self.assertEqual(len(paths), len({path.name for path in paths}))
            with resolved_dataset(output / "peanut_pest.yaml") as (data, counts):
                self.assertIn((output / "images" / "train").as_posix(), data.read_text().replace("\\", "/"))
                self.assertEqual(counts, {"train": 8, "val": 1, "test": 1})

    def test_validation_ap_uses_the_returned_class_ids(self):
        from datetime import datetime, timezone
        box = SimpleNamespace(ap_class_index=[1, 7], ap50=[.73, .52], map50=.625, map=.39, mp=.70, mr=.66)
        model = Mock()
        model.names = NAMES
        model.val.return_value = SimpleNamespace(box=box)
        with patch.dict(sys.modules, {"ultralytics": SimpleNamespace(YOLO=Mock(return_value=model))}):
            metrics = evaluate(Path("synthetic-test.pt"), Path("dataset.yaml"), {"train": 8, "val": 1},
                               model_arch="yolov8s", trained_at=datetime(2026, 12, 4, tzinfo=timezone.utc),
                               epochs=20, imgsz=640, batch=2, workers=2, device="cpu")
        self.assertIsNone(metrics.perClass[0].ap50)
        self.assertEqual(metrics.perClass[1].ap50, .73)
        self.assertEqual(metrics.perClass[7].ap50, .52)
        self.assertEqual(model.val.call_args.kwargs["split"], "val")

    def test_training_retries_cuda_oom_and_publishes_only_evaluated_checkpoint(self):
        class CudaOom(RuntimeError):
            pass

        with TemporaryDirectory() as directory:
            root = Path(directory)
            best = root / "run/weights/best.pt"
            best.parent.mkdir(parents=True)
            best.write_bytes(b"test checkpoint")
            (best.parent.parent / "results.csv").write_text("epoch,loss\n1,1\n2,0.9\n", encoding="utf-8")
            failed, trained = Mock(), Mock()
            failed.train.side_effect = CudaOom()
            trained.trainer = SimpleNamespace(best=str(best), batch_size=4)
            checkpoint = root / "weights/peanut_pest_v8.pt"
            config = root / "data.yaml"
            val = root / "val"
            val.mkdir()
            Image.new("RGB", (8, 8)).save(val / "valid.png")
            config.write_text(f'val: "{val.as_posix()}"\n', encoding="utf-8")
            cuda = SimpleNamespace(OutOfMemoryError=CudaOom, is_available=lambda: False)
            with patch.dict(sys.modules, {"torch": SimpleNamespace(cuda=cuda),
                                          "ultralytics": SimpleNamespace(YOLO=Mock(side_effect=[failed, trained]))}), \
                 patch.object(sys, "argv", ["train_yolov8.py", "--data", str(root / "data.yaml")]), \
                 patch.object(train_yolov8, "WEIGHTS", checkpoint), \
                 patch.object(train_yolov8, "resolved_dataset",
                              return_value=nullcontext((root / "data.yaml", {"train": 8, "val": 1}))), \
                 patch.object(train_yolov8, "evaluate") as assess, patch.object(train_yolov8, "publish") as publish, \
                 patch.object(train_yolov8, "augmented_dataset", return_value=nullcontext(config)):
                train_yolov8.main()
            self.assertEqual(failed.train.call_args.kwargs["batch"], 8)
            self.assertEqual(trained.train.call_args.kwargs["batch"], 4)
            self.assertEqual(assess.call_args.kwargs["epochs"], 2)
            self.assertEqual(publish.call_args.args[0], best)


if __name__ == "__main__":
    unittest.main()
