#!/usr/bin/env python3
"""Generate an original geometric rig and tile for the isolated J-13 journey."""
import hashlib
import json
from pathlib import Path
import struct
import zlib

ROOT = Path(__file__).resolve().parent


def digest(data):
    return hashlib.sha256(data).hexdigest()


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)


def tile():
    # A repeating stepped octagon in a three-color palette.
    pixels = bytearray()
    for y in range(32):
        pixels.append(0)
        for x in range(32):
            distance = abs(x - 15.5) + abs(y - 15.5)
            color = (34, 66, 78) if distance > 13 else (79, 131, 139) if distance > 7 else (190, 153, 94)
            pixels.extend(color)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 32, 32, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(pixels), 9)) + chunk(b"IEND", b""))


def rig():
    def keys(first, last):
        return [{"frame": 0, "rotation": {"axis": [0, 0, 1], "degrees": first}},
                {"frame": 47, "rotation": {"axis": [0, 0, 1], "degrees": last}}]

    return {
        "width": 320, "height": 180, "background": "#142B38",
        "fps": {"numerator": 24, "denominator": 1}, "frameCount": 48,
        "coordinateFrame": {"handedness": "RIGHT_HANDED", "upAxis": "Y", "unit": "METRE"},
        "camera": {"position": [3, 2, 6], "lookAt": [0, 0.8, 0],
                   "verticalFovDegrees": 46, "near": 0.1, "far": 25},
        "bones": [
            {"id": "column", "parent": None, "restPosition": [0, 0, 0], "tip": [0, 1, 0],
             "radius": 0.14, "color": "#D29853", "maxDeviationDegrees": 20, "keyframes": keys(-8, 8)},
            {"id": "pointer", "parent": "column", "restPosition": [0, 1, 0], "tip": [0.9, 0, 0],
             "radius": 0.09, "color": "#69B9B5", "maxDeviationDegrees": 60, "keyframes": keys(-30, 35)}
        ],
        "endEffector": {"bone": "pointer", "offset": [0.9, 0, 0], "markerRadius": 0.11, "color": "#F2CA79"},
        "floor": {"y": -0.4, "halfExtent": 3, "tiles": 6, "colorA": "#527681", "colorB": "#314951",
                  "textureAssetId": "tile"},
        "assets": [{"id": "tile", "artifactId": "project-binding:tile",
                    "artifactVersionId": "project-binding:tile"}]
    }


def main():
    outputs = {"rig.json": (json.dumps(rig(), indent=2) + "\n").encode(), "tile.png": tile()}
    for name, data in outputs.items():
        (ROOT / name).write_bytes(data)
    manifest = {
        "schemaVersion": "ghatana.media.j13-generated-rig.v1",
        "origin": "ORIGINAL_PROGRAMMATIC_GEOMETRY",
        "license": "CC0-1.0",
        "thirdPartyContent": "NONE",
        "generatorSha256": digest(Path(__file__).read_bytes()),
        "licenseSha256": digest((ROOT / "LICENSE.txt").read_bytes()),
        "files": [{"path": name, "sha256": digest(data), "sizeBytes": len(data)} for name, data in outputs.items()],
        "binding": "The immutable rig uses a project-binding:tile placeholder. The render request binds the exact registered texture version.",
    }
    (ROOT / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")


if __name__ == "__main__":
    main()
