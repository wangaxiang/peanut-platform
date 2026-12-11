"""Prescription generation, editing totals, and export endpoints."""
from typing import Any, Literal

from fastapi import APIRouter, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from rasterio.errors import RasterioIOError
from shapely.errors import ShapelyError

from .agronomy_rules import AMOUNT_KEYS, MapType, NonNegative, PrescriptionConfig, summarize
from .exporter import export_shapefile
from .generator import GenerateRequest, generate

router = APIRouter(prefix="/prescription", tags=["Prescription"])


class ZoneFeature(BaseModel):
    type: Literal["Feature"]
    geometry: dict[str, Any]
    properties: dict[str, Any]


class ZoneCollection(BaseModel):
    type: Literal["FeatureCollection"]
    features: list[ZoneFeature] = Field(min_length=1)


class ZoneRates(BaseModel):
    model_config = ConfigDict(extra="allow")
    zone_id: int = Field(gt=0)
    area_mu: NonNegative = Field(gt=0)
    rate_level: Literal["skip", "low", "medium", "high"]


class FertilizeRates(ZoneRates):
    amount_n: NonNegative
    amount_p: NonNegative
    amount_k: NonNegative
    amount_ca: NonNegative


class SprayRates(ZoneRates):
    dose_per_mu: NonNegative
    dose_unit: Literal["mL/亩", "g/亩"]
    water_l_per_mu: NonNegative


class RecalculateRequest(PrescriptionConfig):
    zones: ZoneCollection


class ExportRequest(BaseModel):
    map_type: MapType
    zones: ZoneCollection


def edited_zones(collection, map_type):
    rates_model = FertilizeRates if map_type == "fertilize" else SprayRates
    rate_keys = AMOUNT_KEYS if map_type == "fertilize" else ("dose_per_mu", "water_l_per_mu")
    zones = collection.model_dump()
    for feature in zones["features"]:
        properties = rates_model.model_validate(feature["properties"]).model_dump()
        if properties["rate_level"] == "skip":
            properties.update(dict.fromkeys(rate_keys, 0.0))
        feature["properties"] = properties
    return zones


@router.post("/generate")
def generate_prescription(request: GenerateRequest):
    try:
        return generate(request)
    except (ValueError, ShapelyError) as exc:
        raise HTTPException(422, str(exc)) from exc
    except RasterioIOError as exc:
        raise HTTPException(422, "无法读取 NDVI GeoTIFF") from exc


@router.post("/recalculate")
def recalculate_prescription(request: RecalculateRequest):
    try:
        return {"summary": summarize(edited_zones(request.zones, request.map_type), request)}
    except (ValidationError, ValueError) as exc:
        raise HTTPException(422, str(exc)) from exc


@router.post("/export/shapefile")
def export_prescription(request: ExportRequest):
    try:
        archive = export_shapefile(edited_zones(request.zones, request.map_type), request.map_type)
    except (ValueError, ShapelyError) as exc:
        raise HTTPException(422, str(exc)) from exc
    return Response(archive, media_type="application/zip",
                    headers={"Content-Disposition": 'attachment; filename="prescription.zip"'})
