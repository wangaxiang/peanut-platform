"""Eigen-CAM feature projection and detection-guided visual saliency."""
from io import BytesIO

import cv2
import numpy as np
from PIL import Image


def eigen_cam(model, image):
    import torch
    from ultralytics.data.augment import LetterBox

    network = model.model
    parameter = next(network.parameters())
    aspect = min(640 / image.width, 640 / image.height)
    width, height = round(image.width * aspect), round(image.height * aspect)
    w, h = max(1, width), max(1, height)
    # LetterBox also rounds the dimensions before its internal resize.
    source = image if width and height else image.resize((w, h))
    prepared = LetterBox(new_shape=(640, 640), auto=False)(image=np.asarray(source))
    tensor = torch.as_tensor(np.ascontiguousarray(prepared.transpose(2, 0, 1)),
                             device=parameter.device, dtype=parameter.dtype).unsqueeze(0) / 255
    activation = []
    layer = network.model[len(network.yaml["backbone"]) - 1]
    handle = layer.register_forward_hook(lambda module, inputs, output: activation.append(output.detach().float().cpu()))
    try:
        with torch.inference_mode():
            network.eval()(tensor)
    finally:
        handle.remove()
    features = activation[-1][0].numpy()
    channels, height, width = features.shape
    pixels = features.reshape(channels, -1).T
    pixels -= pixels.mean(axis=0)
    axis = np.linalg.svd(pixels, full_matrices=False)[2][0]
    response = (pixels @ axis).reshape(height, width)
    if abs(response.min()) > response.max():
        response = -response
    response = cv2.resize(np.maximum(response, 0), (640, 640))
    x, y = round((640-w)/2-.1), round((640-h)/2-.1)
    return response[y:y+h, x:x+w]


def saliency(image, boxes, size):
    rgb = np.asarray(image.resize(size), dtype=np.float32)
    r, g, b = rgb.transpose(2, 0, 1)
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    texture = np.abs(gray - cv2.GaussianBlur(gray, (0, 0), 2))
    color = np.maximum(r - .5*(g+b), 0)
    response = np.zeros(gray.shape, dtype=np.float32)
    sx, sy = size[0] / image.width, size[1] / image.height
    for item in boxes:
        x1, y1, x2, y2 = item["bbox"]
        x1, y1, x2, y2 = int(x1*sx), int(y1*sy), int(np.ceil(x2*sx)), int(np.ceil(y2*sy))
        x1, x2 = (max(0, min(x, size[0])) for x in (x1, x2))
        y1, y2 = (max(0, min(y, size[1])) for y in (y1, y2))
        if x2 <= x1 or y2 <= y1:
            continue
        region = np.s_[y1:y2, x1:x2]
        target = response[region]
        h, w = target.shape
        window = np.outer(np.hanning(h+2)[1:-1], np.hanning(w+2)[1:-1])
        local = (.25 + np.minimum((texture[region] + color[region])/55, 1)) * window * item["confidence"]
        np.maximum(target, local, out=target)
    return response


def heatmap_png(image, boxes=(), activation=None):
    width, height = image.size
    factor = min(960/max(width, height), 1)
    size = max(1, round(width*factor)), max(1, round(height*factor))
    response = saliency(image, boxes, size) if activation is None else cv2.resize(activation, size)
    maximum = float(response.max())
    value = response / maximum if maximum > 0 else response
    rgba = np.zeros((*value.shape, 4), dtype=np.uint8)
    rgba[..., 0] = 255
    rgba[..., 1] = np.clip(172 - 132*value, 0, 255)
    rgba[..., 2] = 38
    rgba[..., 3] = np.clip((value - .25) / .75 * 215, 0, 215)
    rgba[rgba[..., 3] == 0] = 0
    png = BytesIO()
    Image.fromarray(rgba).save(png, format="PNG")
    return png.getvalue()
