"""Synthetic chequered flags and chequered/striped distractors, composited onto real luma backgrounds.

A flag is a cloth surface in 3D: a chequer texture on a (u, v) sheet, waved, drooped, optionally folded or wrapped
round its pole, rotated and projected with perspective, then shaded and splatted with a depth test. Distractors are
rigid planar patterns (long chequered banners, stripes) that must not be reported. Every random draw comes from the
`numpy.random.Generator` passed in, so a seed fixes the output.
"""

import math

import cv2
import numpy as np

# Flag cloth size (larger side of its box) as a fraction of the frame width. 15 px at 1280 is the small end.
MIN_FLAG_FRAC = 15 / 1280
MAX_FLAG_FRAC = 0.30
MAX_RENDER_PX = 420


def _rotation(rng):
    roll = math.radians(rng.uniform(-60, 60) if rng.random() < 0.7 else rng.choice([-1, 1]) * rng.uniform(60, 110))
    yaw = math.radians(rng.uniform(-70, 70))
    pitch = math.radians(rng.uniform(-35, 35))
    cz, sz, cy, sy, cx, sx = math.cos(roll), math.sin(roll), math.cos(yaw), math.sin(yaw), math.cos(pitch), math.sin(pitch)
    rz = np.array([[cz, -sz, 0], [sz, cz, 0], [0, 0, 1]])
    ry = np.array([[cy, 0, sy], [0, 1, 0], [-sy, 0, cy]])
    rx = np.array([[1, 0, 0], [0, cx, -sx], [0, sx, cx]])
    return rz @ ry @ rx


def _cloth(rng, nu, nv, aspect):
    """3D points [nv, nu, 3] of the waved cloth; u runs from the pole (0) to the fly (1), v down the hoist."""
    u, v = np.meshgrid(np.linspace(0, 1, nu), np.linspace(0, 1, nv))
    x, y, z = u.copy(), v / aspect, np.zeros_like(u)
    amp = rng.uniform(0.0, 0.22)
    k, kv, phase = rng.uniform(0.4, 2.8), rng.uniform(-0.8, 0.8), rng.uniform(0, 2 * math.pi)
    z += amp * (0.25 + u) * np.sin(2 * math.pi * (k * u + kv * v) + phase)
    if rng.random() < 0.35:  # second, finer ripple
        z += rng.uniform(0, 0.06) * np.sin(2 * math.pi * (rng.uniform(3, 6) * u + rng.uniform(-2, 2) * v) + rng.uniform(0, 6))
    x *= 1 - 0.5 * amp * min(k, 2)  # waves take up cloth length
    y += rng.uniform(0, 0.5) * u**2  # the fly droops
    if rng.random() < 0.25:  # fold the fly back over itself
        uf, ang = rng.uniform(0.45, 0.85), rng.uniform(math.pi / 2, math.pi)
        d = np.clip(x - uf * x.max(), 0, None)
        x, z = np.where(d > 0, uf * x.max() + d * math.cos(ang), x), np.where(d > 0, z + d * math.sin(ang), z)
    if rng.random() < 0.25:  # wrap the hoist part round the pole (partly furled)
        uw, r = rng.uniform(0.2, 0.8), rng.uniform(0.02, 0.07)
        s = np.clip(uw - u, 0, None)
        wrapped = s > 0
        x = np.where(wrapped, r * np.sin(s / r), x - uw)
        z = np.where(wrapped, z * 0.2 + r * (1 - np.cos(s / r)), z)
    return np.stack([x, y, z], axis=-1)


def _checker(rng, nu, nv, cols, rows):
    u, v = np.meshgrid(np.arange(nu) * cols / nu, np.arange(nv) * rows / nv)
    cell = (np.floor(u).astype(int) + np.floor(v).astype(int)) % 2
    if rng.random() < 0.3:  # backlit or low contrast
        dark = rng.uniform(35, 100)
        light = rng.uniform(dark + 35, min(dark + 110, 200))
    else:
        dark, light = rng.uniform(0, 80), rng.uniform(150, 250)
    if rng.random() < 0.5:
        cell = 1 - cell
    return np.where(cell == 1, light, dark)


def render_flag(rng, size_px):
    """A flag whose box has its larger side about `size_px`. Returns (luma, alpha, box) with box = (x0, y0, x1, y1)
    of the cloth in the patch; the pole is drawn too but lies outside the box."""
    cols, rows = int(rng.integers(4, 10)), int(rng.integers(3, 8))
    aspect = cols / rows * rng.uniform(0.85, 1.15)
    sup = min(3.0, MAX_RENDER_PX / size_px) if size_px < MAX_RENDER_PX else 1.0
    render = size_px * sup
    nu = int(np.clip(render * 3, 60, 1400))
    nv = int(np.clip(nu / aspect, 40, 1100))
    pts = _cloth(rng, nu, nv, aspect)
    rot = _rotation(rng)
    pts = pts @ rot.T
    dist = rng.uniform(2.5, 8.0)
    depth = pts[..., 2] + dist
    px, py = pts[..., 0] / depth, pts[..., 1] / depth
    # Pole along the hoist (u = 0) in cloth space, past both ends of the cloth.
    pole = np.array([[0, -rng.uniform(0.02, 0.15) / aspect, 0], [0, 1 / aspect + rng.uniform(0.1, 1.0), 0]]) @ rot.T
    pole_xy = pole[:, :2] / (pole[:, 2:] + dist)
    w, h = px.max() - px.min(), py.max() - py.min()
    scale = render / max(w, h)
    margin = 4 + int(0.02 * render)
    ox, oy = -px.min() * scale + margin, -py.min() * scale + margin
    xs, ys = px * scale + ox, py * scale + oy
    pw, ph = int(math.ceil(w * scale)) + 2 * margin, int(math.ceil(h * scale)) + 2 * margin
    # Pad the canvas so the pole fits.
    pole_px = pole_xy * scale + [ox, oy]
    pad_l = int(max(0, -pole_px[:, 0].min()) + 2)
    pad_t = int(max(0, -pole_px[:, 1].min()) + 2)
    pad_r = int(max(0, pole_px[:, 0].max() - pw) + 2)
    pad_b = int(max(0, pole_px[:, 1].max() - ph) + 2)
    xs, ys, pole_px = xs + pad_l, ys + pad_t, pole_px + [pad_l, pad_t]
    pw, ph = pw + pad_l + pad_r, ph + pad_t + pad_b

    # Shade by the surface normal; both faces are printed.
    du = np.gradient(pts, axis=1)
    dv = np.gradient(pts, axis=0)
    n = np.cross(du, dv)
    n /= np.linalg.norm(n, axis=-1, keepdims=True) + 1e-9
    light = rng.normal(size=3)
    light /= np.linalg.norm(light)
    ambient = rng.uniform(0.35, 0.7)
    shade = ambient + (1.05 - ambient) * np.abs(n @ light)
    tex = _checker(rng, nu, nv, cols, rows) * shade

    # Depth-tested splat: for each pixel keep the nearest sample.
    xi, yi = np.clip(xs.astype(int), 0, pw - 1).ravel(), np.clip(ys.astype(int), 0, ph - 1).ravel()
    flat = yi * pw + xi
    order = np.lexsort((depth.ravel(), flat))
    first = np.unique(flat[order], return_index=True)[1]
    keep = order[first]
    luma = np.zeros(ph * pw, np.float32)
    alpha = np.zeros(ph * pw, np.float32)
    luma[flat[keep]] = tex.ravel()[keep]
    alpha[flat[keep]] = 1
    luma, alpha = luma.reshape(ph, pw), alpha.reshape(ph, pw)
    # Close pin holes left by the splat.
    closed = cv2.morphologyEx(alpha, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))
    fill = cv2.dilate(luma, np.ones((3, 3), np.uint8))
    luma = np.where((closed > 0) & (alpha == 0), fill, luma)
    alpha = closed
    ys_a, xs_a = np.nonzero(alpha > 0.5)
    box = np.array([xs_a.min(), ys_a.min(), xs_a.max() + 1, ys_a.max() + 1], np.float32)
    if rng.random() < 0.8:
        thick = max(1, int(round(render * rng.uniform(0.008, 0.025))))
        tone = float(rng.choice([rng.uniform(10, 70), rng.uniform(170, 240)]))
        p0, p1 = tuple(int(c) for c in pole_px[0]), tuple(int(c) for c in pole_px[1])
        pole_mask = np.zeros_like(alpha)
        cv2.line(pole_mask, p0, p1, 1.0, thick, cv2.LINE_AA)
        under = pole_mask * (alpha < 0.5)
        luma = luma * (1 - under) + tone * under
        alpha = np.maximum(alpha, under)
    if sup != 1.0:
        out_w, out_h = max(2, int(round(pw / sup))), max(2, int(round(ph / sup)))
        luma = cv2.resize(luma * alpha, (out_w, out_h), interpolation=cv2.INTER_AREA)
        alpha = cv2.resize(alpha, (out_w, out_h), interpolation=cv2.INTER_AREA)
        luma = luma / np.maximum(alpha, 1e-3)
        box = box * [out_w / pw, out_h / ph, out_w / pw, out_h / ph]
    return luma, alpha, box


def _motion_blur(rng, luma, alpha, size_px):
    length = int(rng.uniform(0, min(14, 0.3 * size_px)))
    if length >= 2:
        k = np.zeros((length, length), np.float32)
        k[length // 2, :] = 1
        rot = cv2.getRotationMatrix2D((length / 2 - 0.5, length / 2 - 0.5), rng.uniform(0, 180), 1)
        k = cv2.warpAffine(k, rot, (length, length))
        k /= k.sum()
        pre = cv2.filter2D(luma * alpha, -1, k)
        alpha = cv2.filter2D(alpha, -1, k)
        luma = pre / np.maximum(alpha, 1e-3)
    sigma = rng.uniform(0, 1.2)
    if sigma > 0.3:
        pre = cv2.GaussianBlur(luma * alpha, (0, 0), sigma)
        alpha = cv2.GaussianBlur(alpha, (0, 0), sigma)
        luma = pre / np.maximum(alpha, 1e-3)
    return luma, alpha


def _paste(img, luma, alpha, x, y):
    """Alpha-blend the patch with its top-left at (x, y), clipped to the image."""
    h, w = img.shape
    ph, pw = alpha.shape
    x0, y0, x1, y1 = max(0, x), max(0, y), min(w, x + pw), min(h, y + ph)
    if x1 <= x0 or y1 <= y0:
        return
    a = alpha[y0 - y:y1 - y, x0 - x:x1 - x]
    img[y0:y1, x0:x1] = img[y0:y1, x0:x1] * (1 - a) + luma[y0 - y:y1 - y, x0 - x:x1 - x] * a


def render_distractor(rng, frame_w):
    """A rigid planar pattern that is not a flag: a long chequered banner or a set of stripes."""
    kind = rng.choice(["banner", "stripes"])
    if kind == "banner":
        rows = int(rng.integers(1, 4))
        cols = max(int(rng.integers(8, 32)), 4 * rows + 4)
        cell = 16
        tex = ((np.indices((rows * cell, cols * cell)) // cell).sum(0) % 2).astype(np.float32)
    else:
        n, cell = int(rng.integers(4, 20)), 16
        tex = ((np.arange(n * cell) // cell) % 2).astype(np.float32)[None, :].repeat(int(rng.integers(2, 12)) * cell, 0)
        if rng.random() < 0.5:
            tex = tex.T
    dark, light = rng.uniform(0, 110), rng.uniform(140, 250)
    tex = dark + (light - dark) * tex
    th, tw = tex.shape
    length = rng.uniform(0.08, 0.7) * frame_w
    s = length / max(th, tw)
    src = np.float32([[0, 0], [tw, 0], [tw, th], [0, th]])
    dst = src * s
    jitter = rng.uniform(-0.25, 0.25, size=(4, 2)) * [tw * s, th * s]
    if rng.random() < 0.5:  # strong perspective, like paint on the road
        k = rng.uniform(0.3, 0.8)
        dst[0, 0] += k * tw * s / 2
        dst[1, 0] -= k * tw * s / 2
    dst = dst + jitter * 0.3
    dst -= dst.min(0)
    out_w, out_h = int(dst[:, 0].max()) + 2, int(dst[:, 1].max()) + 2
    m = cv2.getPerspectiveTransform(src, dst.astype(np.float32))
    luma = cv2.warpPerspective(tex, m, (out_w, out_h), flags=cv2.INTER_AREA)
    alpha = cv2.warpPerspective(np.ones_like(tex), m, (out_w, out_h), flags=cv2.INTER_AREA)
    rot = cv2.getRotationMatrix2D((out_w / 2, out_h / 2), rng.uniform(-30, 30), 1)
    cos, sin = abs(rot[0, 0]), abs(rot[0, 1])
    nw, nh = int(out_h * sin + out_w * cos) + 2, int(out_h * cos + out_w * sin) + 2
    rot[0, 2] += nw / 2 - out_w / 2
    rot[1, 2] += nh / 2 - out_h / 2
    luma = cv2.warpAffine(luma, rot, (nw, nh), flags=cv2.INTER_LINEAR)
    alpha = cv2.warpAffine(alpha, rot, (nw, nh), flags=cv2.INTER_LINEAR)
    return luma, alpha


def compose(rng, background, hint_box=None):
    """Composite flags and distractors onto a copy of `background` (uint8 luma). `hint_box` (x0, y0, x1, y1 px) is
    where the real flag was before it was blanked out: a plausible place to put a synthetic one.
    Returns (image uint8, list of flag boxes in px)."""
    img = background.astype(np.float32)
    h, w = img.shape
    for _ in range(int(rng.choice([0, 0, 1, 1, 2, 3]))):
        luma, alpha = render_distractor(rng, w)
        _paste(img, luma, alpha, int(rng.integers(-alpha.shape[1] // 4, w)), int(rng.integers(-alpha.shape[0] // 4, h)))
    boxes = []
    n_flags = int(rng.choice([0, 1, 1, 1, 1, 1, 1, 2]))
    for i in range(n_flags):
        size = w * math.exp(rng.uniform(math.log(MIN_FLAG_FRAC), math.log(MAX_FLAG_FRAC)))
        luma, alpha, box = render_flag(rng, size)
        luma, alpha = _motion_blur(rng, luma, alpha, size)
        gain, offset = rng.uniform(0.7, 1.15), rng.uniform(-25, 25)
        luma = np.clip(luma * gain + offset, 0, 255)
        ph, pw = alpha.shape
        bw, bh = box[2] - box[0], box[3] - box[1]
        if bw > w * 0.9 or bh > h * 0.9:
            continue
        if i == 0 and hint_box is not None and rng.random() < 0.5:
            cx = (hint_box[0] + hint_box[2]) / 2 + rng.normal(0, 0.2) * (hint_box[2] - hint_box[0])
            cy = (hint_box[1] + hint_box[3]) / 2 + rng.normal(0, 0.2) * (hint_box[3] - hint_box[1])
        else:
            cx, cy = rng.uniform(bw / 2, w - bw / 2), rng.uniform(bh / 2, h - bh / 2)
        x = int(round(np.clip(cx - bw / 2, 0, w - bw) - box[0]))
        y = int(round(np.clip(cy - bh / 2, 0, h - bh) - box[1]))
        if rng.random() < 0.2:  # an arm, a rider or a pole in front of part of the flag
            ox, oy = rng.uniform(box[0], box[2]), rng.uniform(box[1], box[3])
            occ = np.ones_like(alpha)
            cv2.ellipse(occ, (int(ox), int(oy)), (max(1, int(bw * rng.uniform(0.1, 0.3))), max(1, int(bh * rng.uniform(0.1, 0.4)))),
                        rng.uniform(0, 180), 0, 360, 0.0, -1)
            alpha = alpha * occ
        _paste(img, luma, alpha, x, y)
        boxes.append([x + box[0], y + box[1], x + box[2], y + box[3]])
    if rng.random() < 0.5:  # video softness
        f = rng.uniform(0.4, 0.85)
        small = cv2.resize(img, (max(8, int(w * f)), max(8, int(h * f))), interpolation=cv2.INTER_AREA)
        img = cv2.resize(small, (w, h), interpolation=cv2.INTER_LINEAR)
    img += rng.normal(0, rng.uniform(0, 4), size=img.shape)
    return np.clip(img, 0, 255).astype(np.uint8), boxes
