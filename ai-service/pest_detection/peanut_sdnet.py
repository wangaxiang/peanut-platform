"""
Peanut-SDNet 自定义模块与 NWD-CIoU 混合损失注册器
（兼容 Ultralytics 8.2 / 8.3 / 8.4+ 与静态 ONNXRuntime 导出，同时供 AutoDL 训练与平台 ai-service 推理共用）

包含三项面向花生密集小目标的轻量改进：
1. SPDConv      : Space-to-Depth 无损下采样卷积（保留微小病斑/蚜虫/红蜘蛛细节）
2. BiFPNConcat  : 快速归一化可学习加权多尺度融合（支持 2 路与 3 路 BiFPN 跨尺度跳连）
3. EMAAttention : 轻量化跨空间高效多尺度注意力（纯 ReduceMean + Conv + GroupNorm，100% 原生 ONNX 兼容）
4. NWD-CIoU Loss: 归一化高斯 Wasserstein 距离与 CIoU 混合回归损失（仅训练期生效，推理零开销）
"""

from __future__ import annotations

from copy import deepcopy
import math
import sys
import torch
import torch.nn as nn
import torch.nn.functional as F


class SPDConv(nn.Module):
    """Space-to-Depth 无损下采样 + 非步长卷积（Sunkara & Luo, ECML PKDD 2022）。"""

    def __init__(self, c1: int, c2: int, k: int = 3):
        super().__init__()
        from ultralytics.nn.modules.conv import Conv

        self.conv = Conv(c1 * 4, c2, k=k, s=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        height, width = x.shape[-2:]
        if height % 2 or width % 2:
            x = torch.nn.functional.pad(x, (0, width % 2, 0, height % 2), mode="replicate")
        return self.conv(
            torch.cat(
                (
                    x[..., ::2, ::2],
                    x[..., 1::2, ::2],
                    x[..., ::2, 1::2],
                    x[..., 1::2, 1::2],
                ),
                dim=1,
            )
        )


class BiFPNConcat(nn.Module):
    """BiFPN 快速归一化可学习加权拼接融合（Tan et al., CVPR 2020）。"""

    def __init__(self, dimension: int = 1, num_inputs: int = 2, eps: float = 1e-4):
        super().__init__()
        self.d = dimension
        self.eps = eps
        self.w = nn.Parameter(torch.ones(num_inputs, dtype=torch.float32), requires_grad=True)

    def forward(self, x: list[torch.Tensor]) -> torch.Tensor:
        w = F.relu(self.w)
        weight = w / (w.sum(dim=0) + self.eps)
        return torch.cat([weight[i] * x[i] for i in range(len(x))], dim=self.d)


class EMAAttention(nn.Module):
    """
    轻量化跨空间高效多尺度注意力 EMA（Ouyang et al., ICASSP 2023）。
    全部使用 ReduceMean / Conv2d / GroupNorm / Softmax / MatMul，保证 100% 静态 ONNX 导出兼容。
    """

    def __init__(self, channels: int, factor: int = 8):
        super().__init__()
        groups = max(1, min(factor, channels))
        while groups > 1 and channels % groups != 0:
            groups -= 1
        self.groups = groups
        gc = channels // groups
        self.softmax = nn.Softmax(dim=-1)
        self.gn = nn.GroupNorm(gc, gc)
        self.conv1x1 = nn.Conv2d(gc, gc, kernel_size=1, stride=1, padding=0)
        self.conv3x3 = nn.Conv2d(gc, gc, kernel_size=3, stride=1, padding=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        b, c, h, w = x.shape
        gc = c // self.groups
        group_x = x.reshape(b * self.groups, gc, h, w)
        x_h = group_x.mean(dim=3, keepdim=True)
        x_w = group_x.mean(dim=2, keepdim=True).permute(0, 1, 3, 2)
        hw = self.conv1x1(torch.cat((x_h, x_w), dim=2))
        x_h, x_w = torch.split(hw, (h, w), dim=2)

        x1 = self.gn(group_x * x_h.sigmoid() * x_w.permute(0, 1, 3, 2).sigmoid())
        x2 = self.conv3x3(group_x)

        x11 = self.softmax(x1.mean(dim=(2, 3), keepdim=True).reshape(b * self.groups, -1, 1).permute(0, 2, 1))
        x12 = x2.reshape(b * self.groups, gc, -1)
        x21 = self.softmax(x2.mean(dim=(2, 3), keepdim=True).reshape(b * self.groups, -1, 1).permute(0, 2, 1))
        x22 = x1.reshape(b * self.groups, gc, -1)
        weights = (torch.matmul(x11, x12) + torch.matmul(x21, x22)).reshape(b * self.groups, 1, h, w)
        return (group_x * weights.sigmoid()).reshape(b, c, h, w)


CUSTOM_MODULES = {
    "SPDConv": SPDConv,
    "BiFPNConcat": BiFPNConcat,
    "EMAAttention": EMAAttention,
}

_REGISTERED = False
_ORIG_PARSE_MODEL = None
_ORIG_BBOX_LOSS_FORWARD = None


def _proxy_parse_model(d: dict, ch: list[int], verbose: bool = True):
    """
    版本无关的 Ultralytics parse_model 代理封装：
    1. 将 SPDConv / BiFPNConcat / EMAAttention 临时映射为同输入输出契约的原生层交由官方 parse_model 计算通道与缩放；
    2. 官方构图完成后，将对应层替换为真实自定义模块并保留 .i / .f / .type / .np 元信息。
    """
    backbone = d.get("backbone", [])
    head = d.get("head", [])
    proxy_d = deepcopy(d)
    replacements: dict[int, tuple[str, list, int | list[int]]] = {}

    idx = 0
    for section in ("backbone", "head"):
        rows = proxy_d.get(section, [])
        for row in rows:
            f, n, m_name, args = row[0], row[1], row[2], list(row[3])
            if isinstance(m_name, str) and m_name in CUSTOM_MODULES:
                replacements[idx] = (m_name, args, f)
                if m_name == "SPDConv":
                    # 与 Conv([c2, k, 2]) 具有完全一致的宽度缩放和 stride=2 通道/空间契约
                    row[2] = "Conv"
                    row[3] = [args[0], 3, 2]
                elif m_name == "BiFPNConcat":
                    row[2] = "Concat"
                    row[3] = [args[0] if args else 1]
                elif m_name == "EMAAttention":
                    row[2] = "nn.Identity"
                    row[3] = []
            idx += 1

    model, save = _ORIG_PARSE_MODEL(proxy_d, ch, verbose=False if replacements else verbose)

    if replacements:
        # 追踪每层输出通道数，供 EMAAttention 精确获取当前宽度缩放后的通道数
        out_channels: list[int] = []
        in_ch = ch[-1] if isinstance(ch, (list, tuple)) else int(ch)
        for i, layer in enumerate(model):
            if i in replacements:
                m_name, orig_args, f = replacements[i]
                if m_name == "SPDConv":
                    c1 = layer.conv.in_channels
                    c2 = layer.conv.out_channels
                    k = int(orig_args[1]) if len(orig_args) > 1 else 3
                    new_mod = SPDConv(c1, c2, k=k)
                    cur_c = c2
                elif m_name == "BiFPNConcat":
                    dim = int(orig_args[0]) if orig_args else 1
                    num_inputs = len(f) if isinstance(f, (list, tuple)) else 1
                    new_mod = BiFPNConcat(dimension=dim, num_inputs=num_inputs)
                    cur_c = sum(out_channels[x] if x >= 0 else out_channels[i + x] for x in f)
                else:  # EMAAttention
                    c_in = out_channels[f] if isinstance(f, int) and f >= 0 else (out_channels[i + f] if isinstance(f, int) else in_ch)
                    factor = int(orig_args[0]) if orig_args else 8
                    new_mod = EMAAttention(channels=c_in, factor=factor)
                    cur_c = c_in
                new_mod.i = layer.i
                new_mod.f = layer.f
                new_mod.type = f"peanut_sdnet.{m_name}"
                new_mod.np = sum(p.numel() for p in new_mod.parameters())
                model[i] = new_mod
                out_channels.append(cur_c)
            else:
                out_channels.append(_infer_layer_out_channels(layer, out_channels, in_ch))

    return model, save


def _infer_layer_out_channels(layer: nn.Module, prev_ch: list[int], initial_ch: int) -> int:
    f = getattr(layer, "f", -1)
    if isinstance(layer, nn.Sequential) and len(layer):
        return _infer_layer_out_channels(layer[-1], prev_ch, initial_ch)
    if isinstance(layer, nn.Conv2d):
        return layer.out_channels
    if hasattr(layer, "conv") and isinstance(layer.conv, nn.Conv2d):
        return layer.conv.out_channels
    if hasattr(layer, "cv2") and hasattr(layer.cv2, "conv") and isinstance(layer.cv2.conv, nn.Conv2d):
        return layer.cv2.conv.out_channels
    if layer.__class__.__name__ == "Concat" and isinstance(f, (list, tuple)):
        return sum(prev_ch[x] if x >= 0 else prev_ch[len(prev_ch) + x] for x in f)
    if isinstance(f, int):
        return prev_ch[f] if f >= 0 else (prev_ch[len(prev_ch) + f] if prev_ch else initial_ch)
    return prev_ch[-1] if prev_ch else initial_ch


def register_peanut_sdnet() -> None:
    """将自定义模块注入 Ultralytics 命名空间并挂载兼容层解析器（幂等可重复调用）。"""
    global _REGISTERED, _ORIG_PARSE_MODEL
    if _REGISTERED:
        return
    # 确保跨环境（AutoDL -> 平台 ai-service）反序列化 .pt 权重时都能找到 peanut_sdnet 模块名
    sys.modules.setdefault("peanut_sdnet", sys.modules[__name__])
    import ultralytics.nn.modules as nn_modules
    import ultralytics.nn.modules.block as nn_block
    import ultralytics.nn.modules.conv as nn_conv
    import ultralytics.nn.tasks as nn_tasks

    for name, cls in CUSTOM_MODULES.items():
        setattr(nn_modules, name, cls)
        setattr(nn_block, name, cls)
        setattr(nn_conv, name, cls)
        setattr(nn_tasks, name, cls)

    _ORIG_PARSE_MODEL = nn_tasks.parse_model
    nn_tasks.parse_model = _proxy_parse_model
    _REGISTERED = True


def wasserstein_nwd(
    pred_xyxy: torch.Tensor,
    target_xyxy: torch.Tensor,
    constant: float = 12.8,
    eps: float = 1e-7,
) -> torch.Tensor:
    """
    计算二维高斯建模下的归一化 Wasserstein 距离相似度 NWD ∈ (0, 1]（Wang et al., 2021）。
    输入 pred_xyxy / target_xyxy 形状为 (N, 4)，输出形状为 (N, 1)。
    """
    pw = (pred_xyxy[..., 2] - pred_xyxy[..., 0]).clamp(min=eps)
    ph = (pred_xyxy[..., 3] - pred_xyxy[..., 1]).clamp(min=eps)
    px = (pred_xyxy[..., 0] + pred_xyxy[..., 2]) * 0.5
    py = (pred_xyxy[..., 1] + pred_xyxy[..., 3]) * 0.5

    tw = (target_xyxy[..., 2] - target_xyxy[..., 0]).clamp(min=eps)
    th = (target_xyxy[..., 3] - target_xyxy[..., 1]).clamp(min=eps)
    tx = (target_xyxy[..., 0] + target_xyxy[..., 2]) * 0.5
    ty = (target_xyxy[..., 1] + target_xyxy[..., 3]) * 0.5

    w2_sq = (px - tx).square() + (py - ty).square() + ((pw - tw).square() + (ph - th).square()) * 0.25
    return torch.exp(-torch.sqrt(w2_sq + eps) / constant).unsqueeze(-1)


def enable_nwd_bbox_loss(nwd_weight: float = 0.5, constant: float = 12.8) -> None:
    """
    挂载 NWD-CIoU 混合边界框回归损失：
      L_box = (1 - nwd_weight) * (1 - CIoU) + nwd_weight * (1 - NWD)
    当 nwd_weight == 0 时自动恢复官方原生 BboxLoss.forward。
    """
    global _ORIG_BBOX_LOSS_FORWARD
    from ultralytics.utils import loss as ul_loss
    from ultralytics.utils.metrics import bbox_iou
    from ultralytics.utils.tal import bbox2dist

    if _ORIG_BBOX_LOSS_FORWARD is None:
        _ORIG_BBOX_LOSS_FORWARD = ul_loss.BboxLoss.forward

    if nwd_weight <= 0:
        ul_loss.BboxLoss.forward = _ORIG_BBOX_LOSS_FORWARD
        return

    if not 0.0 < nwd_weight <= 1.0:
        raise ValueError("nwd_weight must be in (0, 1]")

    def nwd_ciou_forward(
        self,
        pred_dist: torch.Tensor,
        pred_bboxes: torch.Tensor,
        anchor_points: torch.Tensor,
        target_bboxes: torch.Tensor,
        target_scores: torch.Tensor,
        target_scores_sum: torch.Tensor,
        fg_mask: torch.Tensor,
        imgsz: torch.Tensor | None = None,
        stride: torch.Tensor | None = None,
    ):
        fg_idx = fg_mask.nonzero(as_tuple=True)
        weight = target_scores[fg_idx].sum(-1, keepdim=True)
        pred_fg = pred_bboxes[fg_idx]
        target_fg = target_bboxes[fg_idx]

        iou = bbox_iou(pred_fg, target_fg, xywh=False, CIoU=True)
        if stride is not None and pred_fg.numel() > 0:
            # 将特征图尺度还原为像素尺度，使 C=12.8 在 P2/P3/P4 三层跨尺度严格一致
            s = stride[fg_idx[1]]
            scale = float(imgsz.max().item()) / 640.0 if imgsz is not None else 1.0
            nwd = wasserstein_nwd(pred_fg * s, target_fg * s, constant=constant * max(scale, 0.5))
        elif pred_fg.numel() > 0:
            nwd = wasserstein_nwd(pred_fg, target_fg, constant=2.0)
        else:
            nwd = iou.new_zeros((0, 1))

        loss_iou = (((1.0 - nwd_weight) * (1.0 - iou) + nwd_weight * (1.0 - nwd)) * weight).sum() / target_scores_sum

        if self.dfl_loss:
            target_ltrb = bbox2dist(anchor_points, target_bboxes, self.dfl_loss.reg_max - 1)
            loss_dfl = self.dfl_loss(pred_dist[fg_idx].view(-1, self.dfl_loss.reg_max), target_ltrb[fg_idx]) * weight
            loss_dfl = loss_dfl.sum() / target_scores_sum
        elif imgsz is not None and stride is not None:
            target_ltrb = bbox2dist(anchor_points, target_bboxes) * stride
            target_ltrb[..., 0::2].div_(imgsz[1])
            target_ltrb[..., 1::2].div_(imgsz[0])
            pred_d = pred_dist * stride
            pred_d[..., 0::2].div_(imgsz[1])
            pred_d[..., 1::2].div_(imgsz[0])
            loss_dfl = (F.l1_loss(pred_d[fg_idx], target_ltrb[fg_idx], reduction="none").mean(-1, keepdim=True) * weight).sum() / target_scores_sum
        else:
            loss_dfl = torch.tensor(0.0, device=pred_dist.device)

        return loss_iou, loss_dfl

    ul_loss.BboxLoss.forward = nwd_ciou_forward
    print(f"[NWD-CIoU] 已启用混合回归损失: lambda_nwd={nwd_weight}, C={constant}")


def transfer_pretrained_weights(model, pretrained_path: str) -> tuple[int, int]:
    """
    将官方 yolo11s.pt 中所有形状完全匹配的层权重迁移至改进后的 Peanut-SDNet，
    避免从零随机初始化导致的收敛慢与精度下降。
    """
    from ultralytics import YOLO

    src = YOLO(pretrained_path, task="detect")
    src_sd = src.model.state_dict()
    dst_sd = model.model.state_dict()
    matched = {}
    for k, v in dst_sd.items():
        if k in src_sd and src_sd[k].shape == v.shape:
            matched[k] = src_sd[k]
    dst_sd.update(matched)
    model.model.load_state_dict(dst_sd, strict=False)
    del src
    return len(matched), len(dst_sd)
