# Renders the Cams app icon (2x2 camera grid + red "rec" dot) on the 108-unit adaptive-icon grid.
import sys
from PIL import Image, ImageDraw
out, size = sys.argv[1], int(sys.argv[2])
S = 4  # supersampling
W = size * S
img = Image.new("RGB", (W, W), (0x1B, 0x2A, 0x41))
d = ImageDraw.Draw(img)
# iOS shows the full square (masked by the system); scale the 108 grid so the 48-unit glyph
# fills ~60% of the icon
k = W / 80.0
off = (80 - 48) / 2.0
def box(x0, y0, x1, y1):
    return [(off + x0) * k, (off + y0) * k, (off + x1) * k, (off + y1) * k]
tiles = [(0, 0, 22, 22, (255, 255, 255)), (26, 0, 48, 22, (0xA0, 0xC9, 0xFF)),
         (0, 26, 22, 48, (0xA0, 0xC9, 0xFF)), (26, 26, 48, 48, (0xA0, 0xC9, 0xFF))]
for x0, y0, x1, y1, c in tiles:
    d.rounded_rectangle(box(x0, y0, x1, y1), radius=4 * k, fill=c)
d.ellipse(box(4, 4, 10, 10), fill=(0xE5, 0x39, 0x35))
img.resize((size, size), Image.LANCZOS).save(out)
