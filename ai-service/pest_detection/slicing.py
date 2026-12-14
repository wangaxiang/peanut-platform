"""Full-image and lesion-aware zero-blindspot adaptive slicing inference."""
from itertools import zip_longest
from math import ceil

import cv2
import numpy as np
from PIL import ImageEnhance

TILE = 640
STRIDE = 512
MAX_TILES = 16
MAX_ADAPTIVE_TILES = 6
ADAPTIVE_BUDGET_RATIO = 0.6
OVERLAP_RATIO = 0.2
MIN_CONF = 0.25
DEFAULT_CONF = 0.45
MODES = ("auto", "standard", "fixed_sahi", "adaptive")


def iou(a, b):
    area = lambda box: max(0.0, box[2] - box[0]) * max(0.0, box[3] - box[1])
    shared = area((max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])))
    union = area(a) + area(b) - shared
    return shared / union if union else 0.0


def ios(inner, outer):
    """Intersection over smaller/inner box area (for clipped fragment suppression)."""
    inner_area = max(0.0, inner[2] - inner[0]) * max(0.0, inner[3] - inner[1])
    if inner_area <= 0:
        return 0.0
    shared = max(0.0, min(inner[2], outer[2]) - max(inner[0], outer[0])) * max(
        0.0, min(inner[3], outer[3]) - max(inner[1], outer[1])
    )
    return shared / inner_area


def windows(width, height, cap=MAX_TILES):
    """Native 640-pixel windows (kept for ROI crops and backward-compatible tests)."""
    span_x, span_y = max(0, width - TILE), max(0, height - TILE)
    nx, ny = (1 + ceil(span / STRIDE) for span in (span_x, span_y))
    while cap is not None and nx * ny > cap:
        if nx > 1 and (ny == 1 or span_x / (nx - 1) <= span_y / (ny - 1)):
            nx -= 1
        else:
            ny -= 1
    xs = np.linspace(0, span_x, nx, dtype=int) if nx > 1 else [span_x // 2]
    ys = np.linspace(0, span_y, ny, dtype=int) if ny > 1 else [span_y // 2]
    return [(int(x), int(y), min(int(x) + TILE, width), min(int(y) + TILE, height)) for y in ys for x in xs]


def coverage_windows(width, height, overlap=OVERLAP_RATIO):
    """
    零盲区动态视窗划分（解决 4624x3472 等超高清图固定 640px 切片留下 60% 盲区与腰斩虫体的问题）：
      - <= 640px: 不切片
      - 641~1280px: 按实际长宽自适应 1x2 / 2x1 / 2x2 重叠窗口
      - 1281~2400px: 2x2 ~ 3x2 零盲区重叠视窗
      - > 2400px: 3x3（或按长宽比 4x3 / 3x4，上限 12 块）零盲区动态大视窗
    每个像素保证 100% 被至少一个视窗完整覆盖且相邻视窗保有约 20% 重叠区。
    """
    if width <= TILE and height <= TILE:
        return [(0, 0, width, height)]

    longest = max(width, height)
    if longest <= 1280:
        max_axis = 2
    elif longest <= 2400:
        max_axis = 3
    else:
        max_axis = 3 if min(width, height) >= 0.65 * longest else 4

    def axis_segments(length, target_count):
        if length <= TILE:
            return [(0, length)]
        n = max(2, target_count) if length > int(TILE * 1.15) else 2
        # 根据目标块数和重叠率反推视窗边长：n * win - (n - 1) * overlap * win >= length
        win = max(TILE, ceil(length / (n - (n - 1) * overlap)))
        win = min(win, length)
        if win >= length:
            return [(0, length)]
        starts = np.linspace(0, length - win, n, dtype=int)
        return [(int(s), min(int(s) + win, length)) for s in starts]

    nx = max_axis if width >= height else max(1, round(max_axis * width / height))
    ny = max_axis if height >= width else max(1, round(max_axis * height / width))
    if width > TILE and nx < 2 and longest > 1280:
        nx = 2
    if height > TILE and ny < 2 and longest > 1280:
        ny = 2

    xs = axis_segments(width, nx)
    ys = axis_segments(height, ny)
    return [(x1, y1, x2, y2) for y1, y2 in ys for x1, x2 in xs]


def _saliency_maps(preview):
    """
    双通道花生农艺显著性图（替代高误触发 Canny）：
      1. canopy_mask : ExG 绿色冠层前景；
      2. anomaly_mask: 局部色度/亮度异常斑块（捕获泥土/枯茎上的白绢病菌丝、蛴螬、褐色茎腐病、叶背锈斑），
                       对纯色背景（如纯土/纯天空/纯白墙）严格响应为 0。
    """
    rgb_u8 = np.asarray(preview, dtype=np.uint8)
    rgb = rgb_u8.astype(np.int16)
    r, g, b = rgb.transpose(2, 0, 1)
    canopy_mask = (2 * g - r - b >= 18) & (g > r)

    # 在 LAB 色彩空间用局部中值/均值背景差检测显著病斑与虫体（光照鲁棒，且纯色/缓变背景响应为 0）
    lab = cv2.cvtColor(rgb_u8, cv2.COLOR_RGB2LAB).astype(np.float32)
    blur = cv2.GaussianBlur(lab, (0, 0), sigmaX=11)
    delta = np.linalg.norm(lab - blur, axis=2)

    # 结合局部对比度与微斑点色差，剔除大面积均匀泥土纹理噪音
    hsv = cv2.cvtColor(rgb_u8, cv2.COLOR_RGB2HSV)
    warm_lesion = (hsv[:, :, 0] <= 32) & (hsv[:, :, 1] >= 45) & (delta >= 14.0)
    bright_mold_or_pest = (hsv[:, :, 2] >= 150) & (hsv[:, :, 1] <= 95) & (delta >= 18.0)
    strong_spot = delta >= 22.0
    anomaly_mask = warm_lesion | bright_mold_or_pest | strong_spot
    return canopy_mask, anomaly_mask


def _is_clipped_fragment(box, tile, image_size, full_boxes, cls):
    """抑制贴近切片内部裁剪边界、且被整图同类完整框覆盖的腰斩残缺框。"""
    tx1, ty1, tx2, ty2 = tile
    iw, ih = image_size
    margin = 4.0
    touches_interior = (
        (tx1 > 0 and box[0] <= tx1 + margin)
        or (ty1 > 0 and box[1] <= ty1 + margin)
        or (tx2 < iw and box[2] >= tx2 - margin)
        or (ty2 < ih and box[3] >= ty2 - margin)
    )
    if not touches_interior:
        return False
    for fcls, _, fbox in full_boxes:
        if fcls == cls and ios(box, fbox) >= 0.75 and iou(box, fbox) < 0.75:
            return True
    return False


def merge(candidates, overlap=0.5):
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


def _pick_spatially_balanced(scored_tiles, budget):
    """在保证高病斑/高疑似优先级的前提下，适度分散选块避免全部扎堆在同一叶片角落。"""
    if len(scored_tiles) <= budget:
        return [tile for _, tile in scored_tiles]
    chosen = []
    deferred = []
    for score, tile in scored_tiles:
        if len(chosen) >= budget:
            break
        if all(iou(tile, prev) < 0.35 for prev in chosen):
            chosen.append(tile)
        else:
            deferred.append(tile)
    for tile in deferred:
        if len(chosen) >= budget:
            break
        chosen.append(tile)
    return chosen


def scan(image, predict, mode, thresholds, priority=()):
    mode = ("adaptive" if max(image.size) > 1280 else "standard") if mode == "auto" else mode
    full_candidates = []
    for cls, score, box in predict(image):
        box = clamp_box(box, *image.size)
        if box[2] > box[0] and box[3] > box[1]:
            full_candidates.append((cls, score, box))
    candidates = list(full_candidates)
    count = 1
    if mode == "standard":
        return candidates, count, mode

    all_tiles = [
        tile for tile in coverage_windows(*image.size) if tile != (0, 0, *image.size)
    ]
    if not all_tiles and not priority:
        return merge(candidates), count, mode

    tiles = all_tiles[:MAX_TILES]
    if mode == "adaptive":
        preview = image.copy()
        preview.thumbnail((640, 640))
        canopy_mask, anomaly_mask = _saliency_maps(preview)
        sx, sy = preview.width / image.width, preview.height / image.height

        must_tiles = []
        salient_tiles = []
        for tile in all_tiles:
            x1, y1, x2, y2 = tile
            py1, py2 = int(y1 * sy), max(int(y1 * sy) + 1, ceil(y2 * sy))
            px1, px2 = int(x1 * sx), max(int(x1 * sx) + 1, ceil(x2 * sx))
            green = float(canopy_mask[py1:py2, px1:px2].mean())
            anomaly = float(anomaly_mask[py1:py2, px1:px2].mean())
            doubtful = any(
                score < thresholds.get(cls, DEFAULT_CONF)
                and x1 <= (box[0] + box[2]) / 2 < x2
                and y1 <= (box[1] + box[3]) / 2 < y2
                for cls, score, box in full_candidates
            )
            if doubtful:
                must_tiles.append((2.0 + anomaly * 4.0 + green, tile))
            elif anomaly >= 0.002 or green >= 0.12:
                # 异常病斑/非绿目标权重高于纯绿叶，优先检出白绢/茎腐/锈斑/蛴螬
                salient_tiles.append((anomaly * 4.0 + green, tile))

        # 无人机 NDVI 胁迫 ROI 优先精检
        preferred = []
        for x1, y1, x2, y2 in priority:
            roi = (
                max(0, x1 - TILE // 5),
                max(0, y1 - TILE // 5),
                min(image.width, x2 + TILE // 5),
                min(image.height, y2 + TILE // 5),
            )
            rx, ry, rw, rh = roi
            roi_tiles = [(rx + a, ry + b, rx + c, ry + d) for a, b, c, d in windows(rw - rx, rh - ry, cap=None)]
            cx, cy = (x1 + x2) / 2, (y1 + y2) / 2
            roi_tiles.sort(key=lambda box: ((box[0] + box[2]) / 2 - cx) ** 2 + ((box[1] + box[3]) / 2 - cy) ** 2)
            preferred.append(roi_tiles[:MAX_TILES])
        priority_tiles = [tile for group in zip_longest(*preferred) for tile in group if tile is not None]

        # 稀疏预算保证：无显式 NDVI priority 时，adaptive 切片数严格 <= fixed_sahi 的 60%（且 <= MAX_ADAPTIVE_TILES）
        fixed_count = len(all_tiles[:MAX_TILES])
        sparse_budget = min(MAX_ADAPTIVE_TILES, max(1, ceil(fixed_count * ADAPTIVE_BUDGET_RATIO))) if fixed_count else 0

        must_tiles.sort(key=lambda item: -item[0])
        salient_tiles.sort(key=lambda item: -item[0])

        chosen_must = [tile for _, tile in must_tiles]
        remaining = max(0, sparse_budget - len(chosen_must))
        chosen_salient = _pick_spatially_balanced(salient_tiles, remaining) if remaining > 0 else []

        if priority_tiles:
            tiles = list(dict.fromkeys(priority_tiles + chosen_must + chosen_salient))[:MAX_TILES]
        else:
            tiles = list(dict.fromkeys(chosen_must + chosen_salient))[: min(fixed_count, MAX_ADAPTIVE_TILES)]

    for tile in tiles:
        x1, y1, x2, y2 = tile
        if tile == (0, 0, *image.size):
            continue
        crop = image.crop(tile)
        for cls, score, box in predict(crop):
            box = clamp_box(box, crop.width, crop.height)
            mapped = clamp_box([box[0] + x1, box[1] + y1, box[2] + x1, box[3] + y1], *image.size)
            if mapped[2] <= mapped[0] or mapped[3] <= mapped[1]:
                continue
            if _is_clipped_fragment(mapped, tile, image.size, full_candidates, cls):
                continue
            candidates.append((cls, score, mapped))
        count += 1
    return merge(candidates), count, mode


def clamp_box(box, width, height):
    return [min(limit, max(0, value)) for value, limit in zip(box, (width, height, width, height), strict=True)]


def image_phash(image):
    pixels = np.asarray(image.convert("L").resize((32, 32)), dtype=np.float32)
    dct = cv2.dct(pixels)[:8, :8].flatten()
    bits = dct > np.median(dct[1:])
    return f"{int(''.join('1' if bit else '0' for bit in bits), 2):016x}"


def disagreement(reference, other):
    used = set()
    matched = 0
    for cls, _, box in sorted(reference, key=lambda item: -item[1]):
        score, index = max(
            ((iou(box, alt), i) for i, (kind, _, alt) in enumerate(other) if cls == kind and i not in used),
            default=(0, -1),
        )
        if score >= 0.5:
            used.add(index)
            matched += score
    return 1 - 2 * matched / (len(reference) + len(other)) if reference or other else 0.0


def uncertainty(image, candidates, full_predict=None):
    margin = max((1 - score for _, score, _ in candidates), default=0.0)
    for i, (cls, score, box) in enumerate(candidates):
        for other_cls, other_score, other_box in candidates[i + 1 :]:
            if cls != other_cls and iou(box, other_box) >= 0.5:
                margin = max(margin, 1 - abs(score - other_score))
    tta = None
    if full_predict is not None:
        base = full_predict(image)
        variants = [full_predict(ImageEnhance.Brightness(image).enhance(factor)) for factor in (0.85, 1.15)]
        tta = round(float(np.mean([disagreement(base, variant) for variant in variants])), 4)
    return dict(marginUncertainty=round(margin, 4), ttaDisagreement=tta, imagePhash=image_phash(image))
