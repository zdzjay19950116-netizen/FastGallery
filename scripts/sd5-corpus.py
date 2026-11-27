"""
SD5 语料生成器：造"有 EXIF 内嵌缩略图"的 12MP JPEG。

为什么要单独造：卡上现成的 `DCIM/FGSD` 是 2.8KB 的小图（`seed.jpg` 复制出来的），
**没有 IFD1 内嵌缩略图**，SD5 的 ② 快路径永远不会被走到，解码顺序占比会全是 0。

结构（每个文件）：
- 主体 4000×3000 / 3000×4000，约 12MP；
- IFD1 内嵌缩略图 320×240（quality 70，20–40KB），这才是 ② 要读的那一段；
- 一部分文件 Orientation=6（竖拍）：像素是横的、显示时旋转 90°，
  用来验证"缩略图也要按方向转"，不然 phase1 会出现横着的竖拍照片。

Pillow 不写 IFD1，所以这里手搓 APP1 段（小端 TIFF、IFD0 → IFD1 → 数据区）。
"""

import io
import math
import os
import random
import struct
import sys

from PIL import Image, ImageDraw, ImageFont

OUT_DIR = r"F:\AndroidDev\testdata\sd5"

# ---------------------------------------------------------------- EXIF（IFD1 内嵌缩略图）


def build_tiff_with_thumbnail(thumb_jpeg: bytes, orientation: int) -> bytes:
    """小端 TIFF：IFD0(只有 Orientation) → IFD1(6 条，含 JPEGInterchangeFormat) → 数据区"""
    ifd0_off = 8
    ifd0_size = 2 + 12 * 1 + 4
    ifd1_off = ifd0_off + ifd0_size
    ifd1_size = 2 + 12 * 6 + 4
    data_off = ifd1_off + ifd1_size
    xres_off = data_off
    yres_off = data_off + 8
    thumb_off = data_off + 16

    tiff = bytearray()
    tiff += b"II" + struct.pack("<H", 42) + struct.pack("<I", ifd0_off)

    # IFD0
    tiff += struct.pack("<H", 1)
    tiff += struct.pack("<HHI", 0x0112, 3, 1) + struct.pack("<HH", orientation, 0)
    tiff += struct.pack("<I", ifd1_off)

    # IFD1
    tiff += struct.pack("<H", 6)
    for tag, typ, count, value in (
        (0x0103, 3, 1, 6),                    # Compression = JPEG
        (0x011A, 5, 1, xres_off),             # XResolution
        (0x011B, 5, 1, yres_off),             # YResolution
        (0x0128, 3, 1, 2),                    # ResolutionUnit = inch
        (0x0201, 4, 1, thumb_off),            # JPEGInterchangeFormat
        (0x0202, 4, 1, len(thumb_jpeg)),      # JPEGInterchangeFormatLength
    ):
        tiff += struct.pack("<HHI", tag, typ, count) + struct.pack("<I", value)
    tiff += struct.pack("<I", 0)

    tiff += struct.pack("<II", 300, 1)
    tiff += struct.pack("<II", 300, 1)
    tiff += thumb_jpeg
    return bytes(tiff)


def inject_app1(jpeg: bytes, tiff: bytes) -> bytes:
    if jpeg[:2] != b"\xFF\xD8":
        raise ValueError("not a jpeg")
    app1 = b"\xFF\xE1" + struct.pack(">H", len(tiff) + 8) + b"Exif\x00\x00" + tiff
    return jpeg[:2] + app1 + jpeg[2:]


# ---------------------------------------------------------------- 画面


def render(seed: int, width: int, height: int) -> Image.Image:
    """渐变底 + 几何块 + 序号文字：可辨识、能看出方向、JPEG 体积又不会太小"""
    rnd = random.Random(seed)
    small = Image.new("RGB", (32, 24))
    pixels = small.load()
    c0 = (rnd.randint(30, 220), rnd.randint(30, 220), rnd.randint(30, 220))
    c1 = (rnd.randint(30, 220), rnd.randint(30, 220), rnd.randint(30, 220))
    for y in range(24):
        for x in range(32):
            t = (x / 31 + y / 23) / 2
            pixels[x, y] = tuple(int(c0[i] * (1 - t) + c1[i] * t) for i in range(3))
    image = small.resize((width, height), Image.BICUBIC)

    draw = ImageDraw.Draw(image)
    for _ in range(6):
        radius = rnd.randint(int(width * 0.05), int(width * 0.22))
        cx = rnd.randint(radius, width - radius)
        cy = rnd.randint(radius, height - radius)
        color = (rnd.randint(0, 255), rnd.randint(0, 255), rnd.randint(0, 255))
        draw.ellipse((cx - radius, cy - radius, cx + radius, cy + radius), fill=color)

    label = f"SD5-{seed:03d}"
    try:
        font = ImageFont.truetype("arial.ttf", int(width * 0.08))
    except OSError:
        font = ImageFont.load_default()
    draw.text((int(width * 0.05), int(height * 0.05)), label, fill=(255, 255, 255), font=font)
    # 左上角一小块纯红：缩略图和整图方向不一致时一眼能看出来
    draw.rectangle((0, 0, width // 12, height // 12), fill=(220, 30, 30))

    # 掺一点细噪点，让 JPEG 体积接近真实照片（纯渐变压得太狠，测不出"整文件读"的代价）
    noise = Image.effect_noise((width, height), 26).convert("RGB")
    return Image.blend(image, noise, 0.16)


def verify(path: str) -> None:
    """自检：确认 APP1 里的 IFD1 真能被解析出 320×240 的缩略图（不然 ② 永远是空跑）"""
    with open(path, "rb") as handle:
        data = handle.read()
    marker = data.find(b"Exif\x00\x00")
    if marker < 0:
        raise SystemExit(f"{path}: no Exif APP1")
    tiff = data[marker + 6:]
    ifd0_count = struct.unpack("<H", tiff[8:10])[0]
    ifd1_off = struct.unpack("<I", tiff[10 + 12 * ifd0_count: 14 + 12 * ifd0_count])[0]
    ifd1_count = struct.unpack("<H", tiff[ifd1_off: ifd1_off + 2])[0]
    ifd1 = {}
    for k in range(ifd1_count):
        offset = ifd1_off + 2 + 12 * k
        tag, _typ, _cnt, value = struct.unpack("<HHII", tiff[offset: offset + 12])
        ifd1[tag] = value
    orientation = struct.unpack("<H", tiff[8 + 2 + 8: 8 + 2 + 10])[0]
    thumb_off = ifd1[0x0201]
    thumb_len = ifd1[0x0202]
    thumb = tiff[thumb_off: thumb_off + thumb_len]
    image = Image.open(io.BytesIO(thumb))
    print(f"{os.path.basename(path)} orientation={orientation} thumb={image.size} {len(thumb) / 1024:.0f}KB")


def main() -> int:
    if len(sys.argv) > 2 and sys.argv[1] == "--verify":
        for name in sys.argv[2:]:
            verify(name)
        return 0
    os.makedirs(OUT_DIR, exist_ok=True)
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 60
    for index in range(1, count + 1):
        # 像素一律横着存（真实相机的做法）；竖拍靠 Orientation=6，显示时才转 90°
        portrait = index % 4 == 0
        width, height = 4000, 3000
        image = render(index, width, height)

        thumb = image.copy()
        thumb.thumbnail((320, 320), Image.BICUBIC)
        thumb_buffer = io.BytesIO()
        thumb.save(thumb_buffer, "JPEG", quality=70)
        thumb_bytes = thumb_buffer.getvalue()

        main_buffer = io.BytesIO()
        image.save(main_buffer, "JPEG", quality=88, subsampling=1)
        jpeg = inject_app1(main_buffer.getvalue(), build_tiff_with_thumbnail(thumb_bytes, 6 if portrait else 1))

        name = f"IMG_{index:03d}.jpg"
        with open(os.path.join(OUT_DIR, name), "wb") as handle:
            handle.write(jpeg)
        if index % 10 == 0:
            print(f"  {name} {len(jpeg) / 1024 / 1024:.2f}MB thumb={len(thumb_bytes) / 1024:.0f}KB", flush=True)

    total = sum(os.path.getsize(os.path.join(OUT_DIR, f)) for f in os.listdir(OUT_DIR))
    print(f"done files={count} total={total / 1024 / 1024:.1f}MB -> {OUT_DIR}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
