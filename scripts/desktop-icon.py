"""Generate the repository's small geometric Kram application icon without dependencies."""
import struct
import zlib
from pathlib import Path

directory = Path(__file__).resolve().parents[1] / "kram-desktop/icons"
directory.mkdir(exist_ok=True)

def png(size):
    pixels = bytearray()
    for y in range(size):
        pixels.append(0)
        for x in range(size):
            u, v = x / size, y / size
            mark = (0.23 < u < 0.36 and 0.2 < v < 0.8) or (0.35 < u < 0.77 and abs(abs(v - 0.5) - (u - 0.34) * 0.75) < 0.07)
            pixels.extend((129, 230, 207, 255) if mark else (18, 29, 43, 255))
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(bytes(pixels), 9)) + chunk(b"IEND", b"")

for size, name in [(32, "32x32.png"), (128, "128x128.png"), (256, "128x128@2x.png")]:
    (directory / name).write_bytes(png(size))
image = png(256)
(directory / "icon.ico").write_bytes(struct.pack("<HHH", 0, 1, 1) + struct.pack("<BBBBHHII", 0, 0, 0, 0, 1, 32, len(image), 22) + image)
# Modern macOS icon containers support PNG-backed icon records.
record = b"ic08" + struct.pack(">I", len(image) + 8) + image
(directory / "icon.icns").write_bytes(b"icns" + struct.pack(">I", len(record) + 8) + record)
