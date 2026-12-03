import sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter
src, out = sys.argv[1], sys.argv[2]
img = Image.open(src).convert("RGB")
W, H = img.size
size = int(W * 0.098)
font = ImageFont.truetype("C:/Windows/Fonts/georgiaz.ttf", size)
parts = [("Negativo", (201, 182, 255)), ("Cero", (255, 255, 255)), ("Positivo", (228, 255, 26))]
d0 = ImageDraw.Draw(img)
widths = [d0.textlength(t, font=font) for t, _ in parts]
# que quepa en el 86 % del ancho
scale = min(1.0, W * 0.86 / sum(widths))
font = ImageFont.truetype("C:/Windows/Fonts/georgiaz.ttf", int(size * scale))
widths = [d0.textlength(t, font=font) for t, _ in parts]
gap = W * 0.004
total = sum(widths) + gap * 2
x0 = (W - total) / 2
y = H * 0.81
layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
glow = Image.new("RGBA", img.size, (0, 0, 0, 0))
dl, dg = ImageDraw.Draw(layer), ImageDraw.Draw(glow)
x = x0
for (t, c), w in zip(parts, widths):
    dg.text((x, y), t, font=font, fill=c + (200,))
    dl.text((x, y), t, font=font, fill=c + (255,))
    x += w + gap
glow = glow.filter(ImageFilter.GaussianBlur(W * 0.012))
img = Image.alpha_composite(img.convert("RGBA"), glow)
img = Image.alpha_composite(img, layer)
img.convert("RGB").save(out, quality=95)
print("ok", out)
