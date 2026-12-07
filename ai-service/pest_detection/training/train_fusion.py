"""Train a capture-time fusion head from reviewed, field-grouped JSONL records."""
import argparse
import json
from pathlib import Path
from random import Random
import sys
from tempfile import NamedTemporaryFile

import torch
from torch.nn import functional as F

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from pest_detection.agronomic_fusion import AgronomicFusionHead, FusionRequest, NAMES, SENSORS, features, rescore
from pest_detection.metrics import atomic_json

CONFUSABLE = ({"叶斑病", "锈病"}, {"茎腐病", "白绢病"})
DEFAULT_OUTPUT = Path(__file__).resolve().parents[2] / "weights" / "agronomic_fusion.pt"


def load_samples(path):
    samples = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        if row.get("simulated", row.get("is_simulated", False)):
            continue
        field = row.get("fieldId", row.get("field_id"))
        if field is None:
            raise ValueError("Every training row needs fieldId for grouped validation")
        # Expert fields are read solely as labels. They never enter FusionRequest or feature encoding.
        label = row.get("label", row.get("expertLabel"))
        if row.get("expert_status", row.get("expertStatus")) == "rejected":
            label = []
        if label is None:
            label = row.get("expert_pest_name", row.get("expertPestName"))
        if label is None:
            raise ValueError("Provide a terminal label (use [] for a verified negative)")
        labels = {label} if isinstance(label, str) else set(label)
        if not labels.issubset(NAMES):
            raise ValueError(f"Unknown supervised label: {labels}")
        visual = row.get("visionFeatures", row.get("vision_features", row))
        request = FusionRequest(detections=visual.get("detections", []),
                                suspectedDetections=visual.get("suspectedDetections", []),
                                envSnapshot=row.get("envSnapshot") or row.get("env_snapshot") or {})
        samples.append((str(field), request, labels))
    return samples


def grouped_split(samples, seed):
    fields = sorted({field for field, _, _ in samples})
    if len(fields) < 2:
        raise ValueError("At least two distinct fields are required for grouped validation")
    Random(seed).shuffle(fields)
    holdout = set(fields[:max(1, round(.2*len(fields)))])
    return ([row for row in samples if row[0] not in holdout],
            [row for row in samples if row[0] in holdout], sorted(holdout))


def mask_environment(request, names):
    env = request.envSnapshot.model_copy(update={
        "missingFlags": {**request.envSnapshot.missingFlags, **dict.fromkeys(names, True)}
    })
    return request.model_copy(update={"envSnapshot": env})


def winner(candidates, field):
    ranked = sorted(candidates, key=lambda item: -item[field])
    return ranked[0]["name"] if ranked and ranked[0][field] >= .45 else None


def evaluate(model, validation):
    reports = {}
    for condition, mask in (("observed", ()), ("half_missing", SENSORS[::2]), ("all_missing", SENSORS)):
        counts = {key: [0, 0] for key in ("vision_only", "bayesian_prior", "learned_mlp")}
        denominator = 0
        for _, source, labels in validation:
            request = mask_environment(source, mask)
            rule, trained = rescore(request), rescore(request, model)
            predictions = (winner(rule["candidates"], "visionConf"), winner(rule["candidates"], "fusedConf"),
                           winner(trained["candidates"], "fusedConf"))
            confusable = [group for group in CONFUSABLE if labels & group]
            denominator += bool(confusable)
            for key, value in zip(counts, predictions, strict=True):
                counts[key][0] += value in labels if labels else value is None
                counts[key][1] += any(value in group and value not in labels for group in confusable)
        reports[condition] = {
            key: dict(accuracy=correct/len(validation),
                      confusableMisclassificationRate=confused/denominator if denominator else None)
            for key, (correct, confused) in counts.items()
        }
    return reports


def train(samples, epochs=30, seed=42, dropout=.30, device="auto"):
    if epochs < 1 or not 0 <= dropout <= 1:
        raise ValueError("epochs must be positive and sensor dropout must be in [0,1]")
    training, validation, fields = grouped_split(samples, seed)
    rng = Random(seed)
    torch.manual_seed(seed)
    target = ("cuda" if torch.cuda.is_available() else "cpu") if device == "auto" else device
    model = AgronomicFusionHead().to(target)
    optimizer = torch.optim.AdamW(model.parameters(), lr=.003)
    for _ in range(epochs):
        rng.shuffle(training)
        for start in range(0, len(training), 64):
            batch = training[start:start+64]
            env = [features(mask_environment(request, [key for key in SENSORS if rng.random() < dropout]))
                   for _, request, _ in batch]
            x = torch.tensor(env, dtype=torch.float32, device=target)
            y = torch.tensor([[float(name in labels) for name in NAMES] for _, _, labels in batch], device=target)
            present = x[:, :8] > 0
            visual_winner = x[:, :8].argmax(dim=1, keepdim=True)
            review_truth = torch.where(x[:, :8].amax(dim=1) >= .45, 1-y.gather(1, visual_winner).squeeze(1),
                                       y.amax(dim=1))
            logits, review = model(x)
            sample_loss = F.binary_cross_entropy_with_logits(logits, y, reduction="none")
            loss = (sample_loss * present).sum() / present.sum().clamp(min=1)
            loss += .25 * F.binary_cross_entropy_with_logits(review, review_truth)
            optimizer.zero_grad()
            loss.backward()
            optimizer.step()
    model.cpu().eval()
    return model, dict(epochs=epochs, trainSamples=len(training), validationSamples=len(validation),
                       validationFields=fields, parameterCount=sum(p.numel() for p in model.parameters()),
                       sensorMissingDropout=dropout, results=evaluate(model, validation))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", required=True, type=Path)
    parser.add_argument("--output", default=DEFAULT_OUTPUT, type=Path)
    parser.add_argument("--epochs", default=30, type=int)
    parser.add_argument("--seed", default=42, type=int)
    parser.add_argument("--sensor-dropout", default=.30, type=float)
    parser.add_argument("--device", default="auto")
    args = parser.parse_args()
    if args.output.suffix != ".pt" or args.output.name == "peanut_pest_v8.pt":
        parser.error("Choose a dedicated fusion .pt destination")
    model, report = train(load_samples(args.data), args.epochs, args.seed, args.sensor_dropout, args.device)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=args.output.parent, delete=False) as file:
        staged = Path(file.name)
    try:
        torch.save(model.state_dict(), staged)
        staged.replace(args.output)
    finally:
        staged.unlink(missing_ok=True)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    atomic_json(args.output.with_suffix(".metrics.json"), text)
    print(text)


if __name__ == "__main__":
    main()
