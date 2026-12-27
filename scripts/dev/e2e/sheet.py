"""sheet.py W OUT WIDTH NAME...: pictures of W/out side by side as W/OUT.png; what is only background at the bottom is cut away."""
import sys
from PIL import Image, ImageChops

base, name, width = sys.argv[1], sys.argv[2], int(sys.argv[3])
pictures = []
for n in sys.argv[4:]:
    im = Image.open(f"{base}/out/{n}.png").convert("RGB")
    body = im.crop((0, 0, im.width, im.height - 120 * im.width // 412))         # without the navigation bar
    box = ImageChops.difference(body, Image.new("RGB", body.size, body.getpixel((2, body.height - 3)))).getbbox() or (0, 0, 1, 400)
    end = min(im.height, box[3] + 30)
    pictures.append(im.crop((0, 0, im.width, end)).resize((width, end * width // im.width), Image.LANCZOS))
sheet = Image.new("RGB", (sum(i.width + 8 for i in pictures), max(i.height for i in pictures)), (255, 0, 255))
x = 0
for i in pictures:
    sheet.paste(i, (x, 0))
    x += i.width + 8
sheet.save(f"{base}/{name}.png")
print(f"{base}/{name}.png", sheet.size)
