"""Rescore existing visual hypotheses with capture-time agronomic evidence."""
from functools import lru_cache
import logging
import math
import os
from pathlib import Path

import torch
from torch import nn
from fastapi import APIRouter
from pydantic import BaseModel, Field

from .catalog import LABEL_MAP

router = APIRouter(prefix="/fusion", tags=["Pest"])
LOG = logging.getLogger(__name__)
NAMES = tuple(label["name"] for label in LABEL_MAP.values())
STAGES = ("苗期", "花针期", "结荚期", "饱果期", "收获期", "其他")
SENSORS = ("temperatureC", "humidityPct", "leafWetnessPct", "rainForecast",
           "consecutiveRain", "insectCount", "sporeCount")
STRONG = .72
MIDSEASON = {"花针期", "结荚期", "饱果期"}
# Preferred temperature, humid/dry preference, and stages where the evidence is most informative.
# Neutral moisture for soil-dwelling grubs and bollworm avoids inferring presence from weather alone.
PRIORS = ((20, 30, 1, MIDSEASON), (20, 29, 1, MIDSEASON), (25, 35, 1, {"苗期", "花针期"}),
          (25, 35, 1, MIDSEASON), (16, 28, -1, {"苗期", "花针期"}),
          (25, 35, -1, MIDSEASON), (18, 30, 0, MIDSEASON), (20, 32, 0, MIDSEASON))


class VisualCandidate(BaseModel):
    name: str
    confidence: float = Field(ge=0, le=1)
    areaRatio: float = Field(default=0, ge=0, le=1)
    count: int = Field(default=1, ge=1, le=100000)


class Environment(BaseModel):
    growthStage: str | None = None
    temperatureC: float | None = Field(default=None, allow_inf_nan=False)
    humidityPct: float | None = Field(default=None, ge=0, le=100)
    leafWetnessPct: float | None = Field(default=None, ge=0, le=100)
    rainForecast: bool | None = None
    consecutiveRain: bool | None = None
    insectCount: float | None = Field(default=None, ge=0, allow_inf_nan=False)
    sporeCount: float | None = Field(default=None, ge=0, allow_inf_nan=False)
    sensorAgeMinutes: dict[str, float | None] | float | None = None
    missingFlags: dict[str, bool] = Field(default_factory=dict)


class FusionRequest(BaseModel):
    detections: list[VisualCandidate] = Field(default_factory=list, max_length=10000)
    suspectedDetections: list[VisualCandidate] = Field(default_factory=list, max_length=10000)
    envSnapshot: Environment = Field(default_factory=Environment)


def aggregate(request):
    records = {}
    for tier, candidates in (("confirmed", request.detections), ("suspected", request.suspectedDetections)):
        for item in candidates:
            if item.name not in NAMES:
                continue
            key = (NAMES.index(item.name), tier)
            previous = records.get(key, (0, 0, 0))
            records[key] = (max(previous[0], item.confidence), min(1, previous[1]+item.areaRatio),
                            previous[2]+item.count)
    return records


def readings(env):
    result = {}
    for name in SENSORS:
        value = getattr(env, name)
        age = env.sensorAgeMinutes
        if isinstance(age, dict):
            age = age.get(name)
        available = value is not None and not env.missingFlags.get(name, False)
        if age is not None and (not math.isfinite(age) or age < 0 or age >= 180):
            available = False
        result[name] = (value if available else None,
                        math.exp(-age/60) if available and age is not None else float(available))
    return result


def features(request):
    records = aggregate(request)
    scores = [max((records.get((i, tier), (0, 0, 0))[0] for tier in ("confirmed", "suspected"))) for i in range(8)]
    areas = [min(1, sum(records.get((i, tier), (0, 0, 0))[1] for tier in ("confirmed", "suspected"))) for i in range(8)]
    counts = [min(1, math.log1p(sum(records.get((i, tier), (0, 0, 0))[2]
                              for tier in ("confirmed", "suspected")))/5) for i in range(8)]
    env = request.envSnapshot
    stage = env.growthStage
    stage_flags = [float(stage == value) for value in STAGES[:-1]]
    stage_flags.append(float(bool(stage) and stage not in STAGES[:-1] and stage not in {"未播种", "未设置播期"}))
    normalized, masks, weights = [], [], []
    for name, (value, quality) in readings(env).items():
        if value is None:
            scaled = 0
        elif name == "temperatureC":
            scaled = max(-1, min(1, (value-25)/20))
        elif name.endswith("Pct"):
            scaled = value/100
        elif name.endswith("Count"):
            scaled = min(1, math.log1p(value)/6)
        else:
            scaled = float(value)
        normalized.append(scaled*quality)
        masks.append(float(value is None))
        weights.append(quality)
    return scores + areas + counts + stage_flags + normalized + masks + weights


class AgronomicFusionHead(nn.Module):
    def __init__(self):
        super().__init__()
        self.hidden = nn.Sequential(nn.Linear(51, 64), nn.ReLU(), nn.Linear(64, 32), nn.ReLU())
        self.delta = nn.Linear(32, 8)
        self.gate = nn.Linear(32, 8)
        self.review = nn.Linear(32, 1)

    def forward(self, x):
        hidden = self.hidden(x)
        # Require available capture-time measurements before applying the learned correction.
        quality = x[:, -7:].mean(dim=1, keepdim=True)
        delta = .9 * torch.tanh(self.delta(hidden)) * torch.sigmoid(self.gate(hidden)) * quality
        visual = torch.logit(x[:, :8].clamp(.001, .999))
        return visual + delta, self.review(hidden).squeeze(-1)


def support(index, env, data):
    lo, hi, wet, stages = PRIORS[index]
    stage = env.growthStage
    measures = []
    if stage in stages:
        measures.append((.45, "生育期吻合"))
    elif (index in (1, 3) and stage == "苗期") or (index in (0, 1) and stage == "收获期"):
        measures.append((-.85, "当前生育期出现该症状不典型"))
    value, quality = data["temperatureC"]
    if value is not None:
        measures.append(((.20 if lo <= value <= hi else -.28)*quality,
                         "温度吻合" if lo <= value <= hi else "温度偏离常见区间"))
    if wet:
        moisture = []
        for name, cutoff in (("humidityPct", 80), ("leafWetnessPct", 60),
                             ("rainForecast", 1), ("consecutiveRain", 1)):
            value, quality = data[name]
            if value is not None:
                moisture.append((.55 if value >= cutoff else -.20)*quality*wet)
        if moisture:
            signal = sum(moisture)/len(moisture)
            measures.append((signal, "湿度或降雨条件吻合" if signal > 0 else "湿度或降雨条件不典型"))
    # Counts indicate observation activity, without identifying an insect or spore species.
    return sum(value for value, _ in measures), "；".join(reason for value, reason in measures if abs(value) >= .08)


def sigmoid(value):
    return 1/(1+math.exp(-value))


def rescore(request, model=None):
    data = readings(request.envSnapshot)
    has_measurements = any(value is not None for value, _ in data.values())
    learned = model is not None and has_measurements
    adjustments, probability = [0]*8, None
    inputs = features(request)
    if learned:
        with torch.inference_mode():
            encoded = torch.tensor([inputs], dtype=torch.float32)
            logits, review = model(encoded)
            adjustments = (logits - torch.logit(encoded[:, :8].clamp(.001, .999)))[0].tolist()
            probability = torch.sigmoid(review).item()
    rows = []
    for (index, tier), (vision, area, count) in aggregate(request).items():
        evidence, reason = support(index, request.envSnapshot, data)
        # Absence of all measurements is an exact visual fallback. Stage can still flag an anomaly.
        shift = (adjustments[index] if learned else evidence) if has_measurements else 0
        bounded = min(.999, max(.001, vision))
        fused = sigmoid(math.log(bounded/(1-bounded)) + shift) if shift else vision
        stage = request.envSnapshot.growthStage
        atypical_stage = (stage == "苗期" and index in (1, 3)) or (stage == "收获期" and index in (0, 1))
        humid_spider_mites = index == 5 and (data["humidityPct"][0] or 0) > 85 and data["consecutiveRain"][0] is True
        conflict = vision >= STRONG and (evidence <= -.65 or atypical_stage or humid_spider_mites)
        if conflict:
            fused = max(vision, fused)
        promoted = tier == "suspected" and has_measurements and evidence >= .75
        rows.append(dict(name=NAMES[index], visionConf=round(vision, 5), fusedConf=round(fused, 5),
                         areaRatio=area, count=count, tier="confirmed" if conflict else tier,
                         visionTier=tier, envSupport=round(evidence, 4), agronomicConflict=conflict,
                         promotedCaution=promoted,
                         reason=("视觉与农艺冲突 · 建议专家复核；" if conflict else "") +
                                (reason or "未获得有效农艺证据")))
    rows.sort(key=lambda item: -item["fusedConf"])
    conflict = any(row["agronomicConflict"] for row in rows)
    caution = any(row["promotedCaution"] for row in rows)
    summary = ("视觉与农艺冲突 · 建议专家复核" if conflict else
               "疑似目标的农艺条件高度吻合，建议重点核查" if caution else
               "环境测量缺失或过期，保留纯视觉评分" if not has_measurements else "已结合拍摄时刻农艺条件复核")
    return dict(fusionMode="learned_mlp" if learned else "bayesian_prior", candidates=rows,
                agronomicConflict=conflict, needsReview=conflict or caution or (probability or 0) >= .5,
                reviewProbability=probability, summary=summary, explanation=summary)


@lru_cache(maxsize=1)
def load_head(path, modified):
    model = AgronomicFusionHead()
    model.load_state_dict(torch.load(path, map_location="cpu", weights_only=True))
    return model.eval()


@router.post("/rescore")
def fusion_rescore(request: FusionRequest):
    path = Path(os.getenv("PEST_FUSION_MODEL_PATH", "weights/agronomic_fusion.pt"))
    try:
        model = load_head(path, path.stat().st_mtime_ns)
    except FileNotFoundError:
        model = None
    except (OSError, ValueError, RuntimeError, EOFError, TypeError, KeyError) as failure:
        LOG.warning("Agronomic model unavailable: %s", failure)
        model = None
    return rescore(request, model)
