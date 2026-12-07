import json

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pytest

from pest_detection.agronomic_fusion import (
    AgronomicFusionHead, FusionRequest, features, load_head, rescore,
)
from pest_detection.api import router
from pest_detection.training.train_fusion import grouped_split, load_samples, main


def test_missing_and_expired_measurements_keep_visual_scores_even_with_model():
    request = FusionRequest.model_validate({
        "detections": [{"name": "锈病", "confidence": .81}],
        "envSnapshot": {"growthStage": "苗期", "humidityPct": 95,
                        "sensorAgeMinutes": {"humidityPct": 200}},
    })
    result = rescore(request, AgronomicFusionHead())
    assert result["fusionMode"] == "bayesian_prior"
    assert result["candidates"][0]["fusedConf"] == .81
    assert result["agronomicConflict"] and result["needsReview"]


def test_inference_endpoint_keeps_strong_unusual_box_and_prompts_suspected(monkeypatch, tmp_path):
    monkeypatch.setenv("PEST_FUSION_MODEL_PATH", str(tmp_path / "missing.pt"))
    app = FastAPI()
    app.include_router(router)
    with TestClient(app) as client:
        response = client.post("/pest/fusion/rescore", json={
            "suspectedDetections": [{"name": "白绢病", "confidence": .79}, {"name": "茎腐病", "confidence": .32}],
            "envSnapshot": {"growthStage": "苗期", "temperatureC": 28, "humidityPct": 90, "leafWetnessPct": 84},
        })
    assert response.status_code == 200, response.text
    result = response.json()
    rows = {row["name"]: row for row in result["candidates"]}
    assert rows["白绢病"]["fusedConf"] >= .79
    assert rows["白绢病"]["tier"] == "confirmed"
    assert result["agronomicConflict"] and result["needsReview"]
    assert "专家复核" in rows["白绢病"]["reason"]
    assert rows["茎腐病"]["promotedCaution"] and rows["茎腐病"]["tier"] == "suspected"


def test_train_cli_with_group_holdout_and_no_label_leakage(tmp_path, monkeypatch):
    path = tmp_path / "env_snapshots.jsonl"
    cases = [{
        "field_id": field,
        "vision_features": {"detections": [{"name": "叶斑病", "confidence": .65, "areaRatio": .2},
                                          {"name": "锈病", "confidence": .64, "areaRatio": .16}]},
        "env_snapshot": {"growthStage": "结荚期", "temperatureC": 24 + field,
                         "expert_pest_name": "茎腐病", "humidityPct": 86},
        "expert_status": "revised",
        "expert_pest_name": "锈病" if index % 2 else "叶斑病",
    } for field in range(5) for index in range(4)]
    path.write_text("\n".join(json.dumps(row, ensure_ascii=False) for row in cases), encoding="utf-8")
    samples = load_samples(path)
    assert samples[0][2] != samples[1][2]
    assert features(samples[0][1]) == features(samples[1][1])
    training, validation, _ = grouped_split(samples, 42)
    assert {row[0] for row in training}.isdisjoint({row[0] for row in validation})
    weights = tmp_path / "agronomic_fusion.pt"
    monkeypatch.setattr("sys.argv", ["train_fusion", "--data", str(path), "--output", str(weights),
                                    "--epochs", "2", "--device", "cpu"])
    main()
    assert weights.is_file()
    report = json.loads(weights.with_suffix(".metrics.json").read_text(encoding="utf-8"))
    assert report["parameterCount"] < 50000 and report["validationSamples"] == 4
    for condition in ("observed", "half_missing", "all_missing"):
        assert set(report["results"][condition]) == {"vision_only", "bayesian_prior", "learned_mlp"}
    missing = report["results"]["all_missing"]
    assert missing["vision_only"] == missing["learned_mlp"] == missing["bayesian_prior"]
    head = load_head(weights, weights.stat().st_mtime_ns)
    result = rescore(samples[0][1], head)
    assert result["fusionMode"] == "learned_mlp" and 0 <= result["reviewProbability"] <= 1


def test_training_requires_distinct_fields():
    with pytest.raises(ValueError, match="distinct fields"):
        grouped_split([("only", FusionRequest(), set())], 42)
