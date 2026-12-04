"""Deterministic, illustrated field specimens with aligned annotations."""
from math import cos, hypot, pi, sin
from random import Random

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

from .catalog import SAMPLES


SIZE = (640, 480)
REGIONS = (
    ((105, 78, 228, 174), (413, 94, 547, 173)),   # leaf spot
    ((51, 47, 285, 194), (354, 47, 589, 194)),    # rust
    ((239, 269, 360, 372), (287, 378, 409, 458)),  # stem rot
    ((119, 299, 306, 471), (321, 270, 538, 457)),  # southern blight
    ((266, 171, 329, 224), (342, 220, 416, 269), (229, 235, 278, 281)),  # aphids
    ((86, 102, 215, 200), (420, 213, 566, 299)),  # mites
    ((136, 344, 277, 425), (388, 332, 557, 432)), # grubs
    ((104, 220, 208, 282), (409, 193, 522, 252)), # bollworm
)


def soil(rng):
    image = Image.new("RGB", SIZE, (51, 42, 29))
    draw = ImageDraw.Draw(image)
    for _ in range(420):
        x, y = rng.randrange(640), rng.randrange(480)
        r = rng.randrange(2, 24)
        shade = rng.randrange(28, 91)
        draw.ellipse((x-r, y-r*.6, x+r, y+r*.6), fill=(shade+9, shade, int(shade*.70)))
    image = image.filter(ImageFilter.GaussianBlur(5))
    draw = ImageDraw.Draw(image)
    for _ in range(1250):
        x, y = rng.randrange(640), rng.randrange(480)
        shade = rng.randrange(46, 104)
        draw.line((x, y, x+rng.randrange(3), y+1), fill=(shade, int(shade*.83), int(shade*.64)))
    return image


def leaflet(image, mask, start, tip, width, palette, rng):
    dx, dy = tip[0]-start[0], tip[1]-start[1]
    length = hypot(dx, dy)
    nx, ny = -dy/length, dx/length

    def point(s, side=0):
        bend = 16*sin(pi*s)
        return start[0]+dx*s+nx*(bend+side), start[1]+dy*s+ny*(bend+side)

    def edge(s):
        return width * sin(pi*s)**.76 * (1+.035*sin(s*17*pi))

    steps = [i/44 for i in range(45)]
    border = [point(s, edge(s)) for s in steps] + [point(s, -edge(s)*.87) for s in reversed(steps)]
    ImageDraw.Draw(mask).polygon(border, fill=255)
    draw = ImageDraw.Draw(image, "RGBA")
    draw.polygon([(x+4,y+6) for x,y in border], fill=(17, 22, 10, 115))
    draw.polygon(border, fill=palette[0], outline=palette[1])
    for scale in (.82, .64, .44):
        inner = [point(s, edge(s)*scale) for s in steps] + [point(s, -edge(s)*scale*.62) for s in reversed(steps)]
        draw.polygon(inner, fill=(*palette[1], 30))
    for idx in range(1, 10):
        s = idx / 11
        for direction in (-1, 1):
            e = min(.97, s+.14)
            end = edge(e)*direction*(.78 if direction < 0 else .88)
            draw.line([point(s), point(s+.06, end*.57), point(e, end)], fill=(*palette[2], 120), width=1)
            draw.line([point(s+.06, end*.57), point(e-.02, end*.91)], fill=(*palette[2], 55))
    draw.line([point(s) for s in steps], fill=palette[2], width=2)
    for _ in range(720):
        s = rng.uniform(.025,.97)
        x,y = point(s, edge(s)*rng.uniform(-.8,.91))
        draw.point((x,y), fill=(217, 229, 131, rng.randrange(18, 85)))


def plant(image, rng, wilted, roots):
    draw = ImageDraw.Draw(image)
    stem = [(324, 423), (319, 356), (326, 299), (319, 238), (329, 177), (318, 126)]
    draw.line(stem, fill=(56, 65, 30), width=13, joint="curve")
    draw.line([(x-2,y) for x,y in stem], fill=(136, 145, 70), width=5, joint="curve")
    draw.polygon([(317, 298), (297, 322), (316, 328), (330, 302)], fill=(107, 119, 53))
    draw.polygon([(324, 290), (350, 309), (344, 319), (319, 300)], fill=(116, 135, 62))
    mask = Image.new("L", SIZE)
    for idx, (base, tip, width) in enumerate((
        ((322, 175), (54, 64), 57), ((325, 168), (582, 68), 60),
        ((322, 275), (65, 253), 63), ((325, 270), (584, 225), 67),
    )):
        color = ((91, 96, 43), (156, 155, 69), (179, 183, 97)) if wilted and idx >= 1 else (
            (48+idx*3, 85+idx*3, 39), (132, 155, 68), (168, 184, 95))
        if wilted:
            tip = tip[0], tip[1]+(24 if idx >= 1 else 8)
        leaflet(image, mask, base, tip, width, color, rng)
    if roots:
        for i in range(16):
            x, y = 319 + rng.randrange(-166, 159), rng.randrange(395, 475)
            mid = (int((319+x)/2)+rng.randrange(-20,20), y-25)
            draw.line([(324,365), mid, (x,y)], fill=(146,115,73), width=2 if i%4 == 0 else 1)
    return mask


def dots(draw, box, rng, count, radius, fill, rim=None):
    x1,y1,x2,y2 = box
    for _ in range(count):
        r = rng.randint(*radius)
        x,y = rng.randrange(x1+r+2,x2-r-2), rng.randrange(y1+r+2,y2-r-2)
        draw.ellipse((x-r,y-r,x+r,y+r), fill=fill, outline=rim)
        if r > 2:
            draw.arc((x-r+1,y-r+1,x+r-1,y+r-1), 175, 290, fill=(253,220,126,160))


def stem_damage(draw, box, rng, white):
    x1,y1,x2,y2 = box
    for _ in range(22 if white else 9):
        x,y = rng.randrange(x1+20,x2-20), rng.randrange(y1+14,y2-14)
        r = rng.randrange(7,18)
        if white:
            for i in range(10):
                angle = i*pi/5 + rng.random()/3
                draw.line([(x,y), (x+r*cos(angle)*.6,y+r*sin(angle)*.4),
                           (x+r*cos(angle),y+r*sin(angle))], fill=(250,242,219,165), width=1)
            draw.ellipse((x-2,y-2,x+2,y+2), fill="#a26938", outline="#e4c182")
        else:
            x = int((x + 319*2)/3)
            draw.ellipse((x-r*.7,y-r,x+r*.7,y+r), fill=(49,26,23,170), outline="#784f36")
            draw.line((x-3,y+5,x-2,y-7), fill=(146,112,77,115))


def larva(draw, box, grub):
    x1,y1,x2,y2 = box
    cx,cy = (x1+x2)/2,(y1+y2)/2
    for n in range(15):
        t = n/14
        if grub:
            angle = 1.03+4.25*t
            x,y = cx+45*cos(angle),cy+27*sin(angle)
        else:
            x,y = cx-37+74*t,cy+10*sin(pi*t*1.3)
        r = 8+4*sin(pi*t)
        fill = (231,207,150) if grub else (130,138,60)
        draw.ellipse((x-r,y-r,x+r,y+r), fill=fill, outline="#866536")
        if not grub:
            draw.line((x-r*.7,y-4,x+r*.6,y-4), fill="#e7cd7b", width=2)
        if n == 14:
            draw.ellipse((x-7,y-7,x+7,y+7), fill="#774b31", outline="#bd8a51")
            draw.point((x+3,y-2), fill="#23150c")


def specimen(sample_key):
    label = SAMPLES[sample_key]
    category = label["id"]
    rng = Random(2050+category)
    image = soil(rng)
    leaf_mask = plant(image, rng, category in (2,3), category == 6)
    marks = image.copy() if category in (0,1,5) else image
    draw = ImageDraw.Draw(marks, "RGBA")
    for box in REGIONS[category]:
        if category == 0:
            dots(draw, box, rng, 9, (6,12), "#493125", "#e3c74b")
        elif category == 1:
            dots(draw, box, rng, 150, (1,4), "#a7461f", "#d17a3a")
        elif category in (2,3):
            stem_damage(draw, box, rng, category == 3)
        elif category == 4:
            x1,y1,x2,y2 = box
            for _ in range(24):
                x,y = rng.randrange(x1+5,x2-5),rng.randrange(y1+5,y2-5)
                draw.ellipse((x-2,y-3,x+2,y+3), fill="#2c3013", outline="#7a853e")
                draw.line((x,y-3,x+3,y-6), fill="#574c2a")
                if rng.random() < .25:
                    draw.point((x+3,y+2), fill="#f1e9bd")
        elif category == 5:
            dots(draw, box, rng, 110, (1,2), "#dcda95")
            dots(draw, box, rng, 11, (2,3), "#b7512b")
            x1,y1,x2,y2 = box
            for _ in range(11):
                draw.line([(rng.randrange(x1,x2),rng.randrange(y1,y2)) for _ in range(3)],
                          fill=(244,241,217,95))
        else:
            if category == 7:
                dots(draw, box, rng, 12, (3,7), "#463629", "#8c8d47")
            larva(draw, box, category == 6)
    if marks is not image:
        image.paste(marks, mask=leaf_mask)
    pixels = np.asarray(image, dtype=np.float32)
    y,x = np.ogrid[-1:1:480j, -1:1:640j]
    light = 1.04-.20*(x*x+y*y)*.5-.05*x-.06*y
    grain = np.random.default_rng(95+category).normal(0,1.6,(480,640,1))
    final = np.clip(pixels*light[...,None]+grain,0,255).astype(np.uint8)
    return Image.fromarray(final), REGIONS[category]
