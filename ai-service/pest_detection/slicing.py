"""Full-image and bounded overlapping-window inference."""
from itertools import zip_longest
from math import ceil

import cv2
import numpy as np
from PIL import ImageEnhance

TILE = 640
STRIDE = 512
MAX_TILES = 16
MIN_CONF = 0.25
DEFAULT_CONF = 0.45
MODES = ("auto", "standard", "fixed_sahi", "adaptive")


def iou(a, b):
    area = lambda box: max(0, box[2] - box[0]) * max(0, box[3] - box[1])
    shared = area((max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])))
    union = area(a) + area(b) - shared
    return shared / union if union else 0.0


def windows(width, height, cap=MAX_TILES):
    """Use native 640-pixel windows and relax overlap to stay within budget."""
    span_x, span_y = max(0, width - TILE), max(0, height - TILE)
    nx, ny = (1 + ceil(span / STRIDE) for span in (span_x, span_y))
    while cap is not None and nx * ny > cap:
        # Increase the smaller spacing first to keep coverage balanced.
        if nx > 1 and (ny == 1 or span_x / (nx - 1) <= span_y / (ny - 1)):
            nx -= 1
        else:
            ny -= 1
    xs = np.linspace(0, span_x, nx, dtype=int) if nx > 1 else [span_x // 2]
    ys = np.linspace(0, span_y, ny, dtype=int) if ny > 1 else [span_y // 2]
    return [(int(x), int(y), min(int(x) + TILE, width), min(int(y) + TILE, height)) for y in ys for x in xs]


def merge(candidates, overlap=.5):
    """Class-wise weighted box fusion, preserving the strongest calibrated score."""
    groups = []
    for category, confidence, box in sorted(candidates, key=lambda item: -item[1]):
        group = next((g for g in groups if g[0] == category and iou(box, g[2]) >= overlap), None)
        if group is None:
            groups.append([category, confidence, list(box), confidence])
        else:
            weight = group[3] + confidence
            group[2] = [(a * group[3] + b * confidence) / weight for a, b in zip(group[2], box)]
            group[3] = weight
    return [tuple(group[:3]) for group in groups]


def scan(image, predict, mode, thresholds, priority=()):
    mode = ("adaptive" if max(image.size) > 1280 else "standard") if mode == "auto" else mode
    candidates = list(predict(image))
    count = 1
    if mode == "standard":
        return candidates, count, mode
    tiles = windows(*image.size, cap=None if mode == "adaptive" else MAX_TILES)
    if mode == "adaptive":
        preview = image.copy()
        preview.thumbnail((640, 640))
        rgb = np.asarray(preview, dtype=np.int16)
        r, g, b = rgb.transpose(2, 0, 1)
        mask = (2 * g - r - b >= 18) & (g > r)
        ranked = []
        for tile in tiles:
            x1, y1, x2, y2 = tile
            sx, sy = preview.width / image.width, preview.height / image.height
            patch = mask[int(y1*sy):ceil(y2*sy), int(x1*sx):ceil(x2*sx)]
            green = float(patch.mean())
            doubtful = any(score < thresholds.get(cls, DEFAULT_CONF) and
                           x1 <= (box[0]+box[2])/2 < x2 and y1 <= (box[1]+box[3])/2 < y2
                           for cls, score, box in candidates)
            if green >= .12 or doubtful:
                ranked.append((green + doubtful, tile))
        tiles = [tile for _, tile in sorted(ranked, reverse=True)]
        # Center native-resolution crops on stress zones before the foreground windows.
        preferred = []
        for x1, y1, x2, y2 in priority:
            roi = (max(0, x1 - TILE//5), max(0, y1 - TILE//5),
                   min(image.width, x2 + TILE//5), min(image.height, y2 + TILE//5))
            rx, ry, rw, rh = roi
            roi_tiles = [(rx+a, ry+b, rx+c, ry+d) for a, b, c, d in windows(rw-rx, rh-ry, cap=None)]
            cx, cy = (x1+x2)/2, (y1+y2)/2
            roi_tiles.sort(key=lambda box: ((box[0]+box[2])/2-cx)**2 + ((box[1]+box[3])/2-cy)**2)
            preferred.append(roi_tiles[:MAX_TILES])
        first = [tile for group in zip_longest(*preferred) for tile in group if tile is not None]
        tiles = list(dict.fromkeys(first + tiles))
        tiles = tiles[:MAX_TILES]
    for x1, y1, x2, y2 in tiles:
        if (x1, y1, x2, y2) == (0, 0, *image.size):
            continue
        candidates.extend((cls, score, [box[0]+x1, box[1]+y1, box[2]+x1, box[3]+y1])
                          for cls, score, box in predict(image.crop((x1, y1, x2, y2))))
        count += 1
    return merge(candidates), count, mode


def image_phash(image):
    pixels = np.asarray(image.convert("L").resize((32, 32)), dtype=np.float32)
    dct = cv2.dct(pixels)[:8, :8].flatten()
    bits = dct > np.median(dct[1:])
    return f"{int(''.join('1' if bit else '0' for bit in bits), 2):016x}"


def disagreement(reference, other):
    used = set()
    matched = 0
    for cls, _, box in sorted(reference, key=lambda item: -item[1]):
        score, index = max(((iou(box, alt), i) for i, (kind, _, alt) in enumerate(other)
                            if cls == kind and i not in used), default=(0, -1))
        if score >= .5:
            used.add(index)
            matched += score
    return 1 - 2 * matched / (len(reference) + len(other)) if reference or other else 0.0


def uncertainty(image, candidates, full_predict=None):
    margin = max((1 - score for _, score, _ in candidates), default=0.0)
    for i, (cls, score, box) in enumerate(candidates):
        for other_cls, other_score, other_box in candidates[i+1:]:
            if cls != other_cls and iou(box, other_box) >= .5:
                margin = max(margin, 1 - abs(score - other_score))
    tta = None
    if full_predict is not None:
        base = full_predict(image)
        variants = [full_predict(ImageEnhance.Brightness(image).enhance(factor)) for factor in (.85, 1.15)]
        tta = round(float(np.mean([disagreement(base, variant) for variant in variants])), 4)
    return dict(marginUncertainty=round(margin, 4), ttaDisagreement=tta, imagePhash=image_phash(image))
