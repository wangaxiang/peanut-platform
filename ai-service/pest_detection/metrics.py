import json
from pathlib import Path
from tempfile import NamedTemporaryFile

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, field_validator

from .catalog import LABEL_MAP


class DatasetSummary(BaseModel):
    model_config = ConfigDict(strict=True)
    trainImages: int = Field(gt=0)
    valImages: int = Field(gt=0)


class ClassMetrics(BaseModel):
    model_config = ConfigDict(strict=True)
    name: str
    ap50: float | None = Field(ge=0, le=1, allow_inf_nan=False)
    optimalConf: float | None = Field(default=None, ge=.1, le=.95)


class PestMetrics(BaseModel):
    model_config = ConfigDict(strict=True)
    modelArch: str = Field(min_length=1)
    trainedAt: AwareDatetime
    imgsz: int = Field(gt=0)
    epochs: int = Field(gt=0)
    mAP50: float = Field(ge=0, le=1, allow_inf_nan=False)
    mAP50_95: float = Field(ge=0, le=1, allow_inf_nan=False)
    precision: float = Field(ge=0, le=1, allow_inf_nan=False)
    recall: float = Field(ge=0, le=1, allow_inf_nan=False)
    datasetSummary: DatasetSummary
    perClass: list[ClassMetrics]
    onnxSizeMb: float | None = Field(default=None, ge=0, allow_inf_nan=False)
    avgLatencyMs: float | None = Field(default=None, ge=0, allow_inf_nan=False)
    slicingBenchmark: dict | None = None

    @field_validator("perClass")
    @classmethod
    def class_order(cls, values):
        if [item.name for item in values] != [label["name"] for label in LABEL_MAP.values()]:
            raise ValueError("Per-class metrics must match the configured peanut pest classes in ID order")
        return values


def read_metrics(path: Path):
    try:
        return PestMetrics.model_validate_json(path.with_suffix(".metrics.json").read_bytes()).model_dump(mode="json", exclude_unset=True)
    except (OSError, ValueError):
        return None


def read_history(path):
    try:
        history = json.loads(path.with_suffix(".history.json").read_text(encoding="utf-8"))
        return history if isinstance(history, list) else []
    except (OSError, ValueError):
        return []


def atomic_json(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
    try:
        temporary.write_text(text + "\n", encoding="utf-8")
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def append_history(path, metrics, notes):
    records = read_history(path)
    fields = {"modelArch", "trainedAt", "mAP50", "mAP50_95", "precision", "recall", "epochs"}
    version = max((row.get("version", 0) for row in records
                   if isinstance(row, dict) and isinstance(row.get("version"), int)), default=0) + 1
    records.append({"version": version, **metrics.model_dump(mode="json", include=fields), "notes": notes})
    atomic_json(path.with_suffix(".history.json"), json.dumps(records, ensure_ascii=False, indent=2))
