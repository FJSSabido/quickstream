"""Portada del podcast: un toroide brillante en 3D con la paleta de QuickStream.
Render por ray marching (SDF) con numpy; bloom con OpenCV.
Uso: python torus.py salida.png [tamaño]
"""
import sys
import numpy as np
import cv2

OUT = sys.argv[1]
N = int(sys.argv[2]) if len(sys.argv) > 2 else 3000
R, r = 1.0, 0.36           # radios mayor y menor
PHASE = float(sys.argv[3]) if len(sys.argv) > 3 else 2.2
OFF = float(sys.argv[4]) if len(sys.argv) > 4 else 0.0   # >0 sube el toroide

def hexc(h):
    h = h.lstrip('#')
    return np.array([int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)], dtype=np.float32)

NIGHT, DUSK, PLUM = hexc('1A0B2E'), hexc('2A1450'), hexc('3B1D6E')
VIOLET, LILAC, FIREFLY = hexc('8B5CF6'), hexc('C9B6FF'), hexc('E4FF1A')
PINK = hexc('FF5C8A')

def rot(ax, ay, az):
    cx, sx, cy, sy, cz, sz = np.cos(ax), np.sin(ax), np.cos(ay), np.sin(ay), np.cos(az), np.sin(az)
    X = np.array([[1, 0, 0], [0, cx, -sx], [0, sx, cx]])
    Y = np.array([[cy, 0, sy], [0, 1, 0], [-sy, 0, cy]])
    Z = np.array([[cz, -sz, 0], [sz, cz, 0], [0, 0, 1]])
    return (Z @ Y @ X).astype(np.float32)

M = rot(np.radians(58), np.radians(-22), np.radians(-20))   # orientación del toroide
Minv = M.T

def sdf(p):
    q = p @ Minv.T
    a = np.sqrt(q[:, 0] ** 2 + q[:, 2] ** 2) - R
    return np.sqrt(a ** 2 + q[:, 1] ** 2) - r

def normal(p):
    e = 1e-3
    n = np.stack([
        sdf(p + [e, 0, 0]) - sdf(p - [e, 0, 0]),
        sdf(p + [0, e, 0]) - sdf(p - [0, e, 0]),
        sdf(p + [0, 0, e]) - sdf(p - [0, 0, e])], 1)
    return n / np.linalg.norm(n, axis=1, keepdims=True)

def env(d):
    """Cielo de reflejo: noche arriba, horizonte con resplandor amarillo y violeta."""
    y = d[:, 1:2]
    sky = NIGHT + (PLUM - NIGHT) * np.clip(1 - y, 0, 1) ** 2
    hor = np.exp(-((y - 0.05) / 0.18) ** 2)
    side = np.clip(d[:, 0:1] * 0.5 + 0.5, 0, 1)
    glow = (FIREFLY * side + VIOLET * (1 - side)) * hor * 1.4
    # dos "ventanas" de estudio que dejan reflejos limpios
    k1 = np.clip(d @ np.array([0.55, 0.62, 0.56], np.float32), 0, 1) ** 60 * 5
    k2 = np.clip(d @ np.array([-0.7, 0.3, 0.65], np.float32), 0, 1) ** 40 * 1.6
    return sky + glow + k1[:, None] * np.array([1, 1, 0.92]) + k2[:, None] * LILAC

cam = np.array([0, 0, -4.1], np.float32)
fov = 0.50
img = np.zeros((N, N, 3), np.float32)
emis = np.zeros((N, N, 3), np.float32)
L = np.array([0.5, 0.75, -0.45], np.float32); L /= np.linalg.norm(L)

CH = max(1, 900_000 // N)
for y0 in range(0, N, CH):
    ys = np.arange(y0, min(N, y0 + CH))
    jj, ii = np.meshgrid(np.arange(N), ys)
    u = ((jj + 0.5) / N * 2 - 1) * fov
    v = -((ii + 0.5) / N * 2 - 1) * fov + 0.02 - OFF
    d = np.stack([u, v, np.ones_like(u)], -1).reshape(-1, 3).astype(np.float32)
    d /= np.linalg.norm(d, axis=1, keepdims=True)
    t = np.zeros(len(d), np.float32)
    alive = np.ones(len(d), bool)
    hit = np.zeros(len(d), bool)
    for _ in range(90):
        idx = np.nonzero(alive)[0]
        if len(idx) == 0:
            break
        p = cam + d[idx] * t[idx, None]
        dist = sdf(p)
        t[idx] += dist * 0.95
        h = dist < 2e-4
        hit[idx[h]] = True
        far = t[idx] > 7
        alive[idx[h | far]] = False
    col = np.zeros((len(d), 3), np.float32)
    em = np.zeros((len(d), 3), np.float32)

    # fondo: degradado radial + estrellas
    px = (jj.reshape(-1) + 0.5) / N - 0.5
    py = (ii.reshape(-1) + 0.5) / N - 0.5
    rad = np.sqrt(px ** 2 + (py + 0.02 + OFF * 0.8) ** 2)
    bg = NIGHT * 0.75 + (DUSK - NIGHT * 0.75) * np.clip(1 - rad * 1.9, 0, 1)[:, None] ** 1.6
    col[~hit] = bg[~hit]

    hi = np.nonzero(hit)[0]
    if len(hi):
        p = cam + d[hi] * t[hi, None]
        n = normal(p)
        vdir = -d[hi]
        q = p @ Minv.T
        phi = np.arctan2(q[:, 2], q[:, 0])                      # vuelta grande
        th = np.arctan2(q[:, 1], np.sqrt(q[:, 0] ** 2 + q[:, 2] ** 2) - R)  # vuelta pequeña
        # base: del violeta (negativo) al amarillo (positivo) según la vuelta grande
        s = 0.5 + 0.5 * np.sin(phi + PHASE)
        base = (VIOLET * (1 - s[:, None]) + PINK * (s[:, None] * (1 - s[:, None]) * 1.4)
                + FIREFLY * s[:, None] ** 2.2) * 0.30 + NIGHT * 0.3
        diff = np.clip(n @ L, 0, 1)[:, None]
        # oclusión ambiental barata
        ao = np.ones(len(hi), np.float32)
        for k, hstep in enumerate((0.04, 0.09, 0.16)):
            ao -= (hstep - np.clip(sdf(p + n * hstep), 0, None)) * (2.2 / (k + 1))
        ao = np.clip(ao, 0.25, 1)[:, None]
        refl = d[hi] - 2 * (d[hi] * n).sum(1, keepdims=True) * n
        fres = (0.06 + 0.94 * (1 - np.clip((n * vdir).sum(1), 0, 1)) ** 5)[:, None]
        hv = L + vdir; hv /= np.linalg.norm(hv, axis=1, keepdims=True)
        spec = np.clip((n * hv).sum(1), 0, 1)[:, None] ** 120 * 2.2
        rim = (1 - np.clip((n * vdir).sum(1), 0, 1))[:, None] ** 4 * LILAC * 0.9
        c = base * (0.04 + 1.0 * diff ** 1.4) * ao + env(refl) * (0.10 + 0.9 * fres) * ao * 0.8 + spec + rim
        # líneas helicoidales que brillan (luciérnaga) y otras finas en lila
        band = np.cos(9 * phi + 2 * th)
        line = np.exp(-((1 - band) / 0.010))
        band2 = np.cos(9 * phi - 2 * th + 1.2)
        line2 = np.exp(-((1 - band2) / 0.005))
        tint = (FIREFLY * s[:, None] + VIOLET * (1 - s[:, None])) * 1.3 + 0.15
        light = (0.35 + 0.65 * np.clip(diff + fres, 0, 1))
        glow = line[:, None] * tint * 1.0 * light + line2[:, None] * LILAC * 0.35 * light
        c = c * (1 - 0.6 * line[:, None]) + glow
        col[hi] = c
        em[hi] = glow + spec * 0.5
    sl = slice(ys[0], ys[-1] + 1)
    img[sl] = col.reshape(len(ys), N, 3)
    emis[sl] = em.reshape(len(ys), N, 3)
    print(f"{ys[-1] + 1}/{N}", end="\r", flush=True)

# estrellas (deterministas)
rng = np.random.default_rng(7)
stars = np.zeros((N, N), np.float32)
k = int(N * N / 2500)
sy, sx = rng.integers(0, N, k), rng.integers(0, N, k)
stars[sy, sx] = rng.random(k) ** 3 * 1.6
stars = cv2.GaussianBlur(stars, (0, 0), N / 1800)
mask_bg = (img.sum(2) < 0.6).astype(np.float32)
img += (stars * mask_bg)[..., None] * np.array([0.95, 0.92, 1.0], np.float32) * 3

# bloom
bloom = sum(cv2.GaussianBlur(emis, (0, 0), N * s) * w for s, w in ((0.003, 1.2), (0.012, 1.0), (0.04, 0.9)))
img += bloom
# halo detrás del toroide
yy, xx = np.mgrid[0:N, 0:N].astype(np.float32) / N - 0.5
halo = np.exp(-((xx ** 2 + (yy + 0.02 + OFF * 0.8) ** 2) / 0.06))
img += halo[..., None] * VIOLET * 0.10 * mask_bg[..., None]

# tono (ACES aproximado) + viñeta + gamma
img = np.clip((img * (2.51 * img + 0.03)) / (img * (2.43 * img + 0.59) + 0.14), 0, 1)
vig = 1 - 0.35 * np.clip((np.sqrt(xx ** 2 + yy ** 2) - 0.3) / 0.45, 0, 1) ** 2
img *= vig[..., None]
out = (np.clip(img, 0, 1) * 255 + rng.random(img.shape) * 0.8).astype(np.uint8)
cv2.imwrite(OUT, cv2.cvtColor(out, cv2.COLOR_RGB2BGR))
print("\nok", OUT)
