"""Generate desktop/dropline.ico: a pink->cyan gradient circle on a dark rounded tile.
Usage: python make_icon.py <out.ico>   (needs Pillow; only used at build time)"""
import sys

from PIL import Image, ImageDraw, ImageFilter

S = 256
PINK = (255, 46, 151)
CYAN = (0, 229, 255)


def make():
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(img).rounded_rectangle((0, 0, S - 1, S - 1), radius=56, fill=(16, 14, 26, 255))

    # diagonal pink -> cyan gradient
    grad = Image.new("RGBA", (S, S))
    px = grad.load()
    for y in range(S):
        for x in range(S):
            t = (x + y) / (2 * (S - 1))
            px[x, y] = tuple(int(PINK[i] + (CYAN[i] - PINK[i]) * t) for i in range(3)) + (255,)

    # soft glow behind the disc
    glow = Image.new("L", (S, S), 0)
    ImageDraw.Draw(glow).ellipse((34, 34, S - 34, S - 34), fill=150)
    glow = glow.filter(ImageFilter.GaussianBlur(14))
    img.paste(grad, (0, 0), glow)

    # gradient disc with a dark centre ring (record / "drop" look)
    disc = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(disc)
    d.ellipse((44, 44, S - 44, S - 44), fill=255)
    d.ellipse((100, 100, S - 100, S - 100), fill=0)
    img.paste(grad, (0, 0), disc)
    ImageDraw.Draw(img).ellipse((118, 118, S - 118, S - 118), fill=(240, 240, 255, 255))
    return img


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else "dropline.ico"
    make().save(out, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    print("wrote", out)
