from pathlib import Path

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

    @field_validator("perClass")
    @classmethod
    def class_order(cls, values):
        if [item.name for item in values] != [label["name"] for label in LABEL_MAP.values()]:
            raise ValueError("Per-class metrics must match the configured peanut pest classes in ID order")
        return values


def read_metrics(path: Path):
    try:
        return PestMetrics.model_validate_json(path.with_suffix(".metrics.json").read_bytes()).model_dump(mode="json")
    except (OSError, ValueError):
        return None
