#!/usr/bin/env python3
"""Generate the original nonhuman image inputs and request templates for J-12/J-13."""

from __future__ import annotations

import hashlib
import json
import math
import struct
import zlib
from pathlib import Path


ROOT = Path(__file__).resolve().parent


class Canvas:
    def __init__(self, width: int, height: int, color: tuple[int, int, int, int]):
        self.width = width
        self.height = height
        self.pixels = bytearray(color * (width * height))

    def pixel(self, x: int, y: int, color: tuple[int, int, int, int]) -> None:
        if not (0 <= x < self.width and 0 <= y < self.height):
            return
        offset = (y * self.width + x) * 4
        r, g, b, a = color
        if a == 255:
            self.pixels[offset:offset + 4] = bytes((r, g, b, 255))
        elif a:
            old_r, old_g, old_b, old_a = self.pixels[offset:offset + 4]
            inv = 255 - a
            self.pixels[offset:offset + 4] = bytes((
                (r * a + old_r * inv + 127) // 255,
                (g * a + old_g * inv + 127) // 255,
                (b * a + old_b * inv + 127) // 255,
                min(255, a + (old_a * inv + 127) // 255),
            ))

    def rect(self, x0: int, y0: int, x1: int, y1: int,
             color: tuple[int, int, int, int]) -> None:
        for y in range(max(0, y0), min(self.height, y1)):
            for x in range(max(0, x0), min(self.width, x1)):
                self.pixel(x, y, color)

    def ellipse(self, cx: float, cy: float, rx: float, ry: float,
                color: tuple[int, int, int, int]) -> None:
        left, right = max(0, math.floor(cx - rx)), min(self.width, math.ceil(cx + rx))
        top, bottom = max(0, math.floor(cy - ry)), min(self.height, math.ceil(cy + ry))
        for y in range(top, bottom):
            for x in range(left, right):
                if ((x + 0.5 - cx) / rx) ** 2 + ((y + 0.5 - cy) / ry) ** 2 <= 1:
                    self.pixel(x, y, color)

    def polygon(self, points: list[tuple[float, float]],
                color: tuple[int, int, int, int]) -> None:
        min_y = max(0, math.floor(min(y for _, y in points)))
        max_y = min(self.height, math.ceil(max(y for _, y in points)))
        for y in range(min_y, max_y):
            scan_y = y + 0.5
            crossings = []
            for i, (x1, y1) in enumerate(points):
                x2, y2 = points[(i + 1) % len(points)]
                if (y1 <= scan_y < y2) or (y2 <= scan_y < y1):
                    crossings.append(x1 + (scan_y - y1) * (x2 - x1) / (y2 - y1))
            crossings.sort()
            for left, right in zip(crossings[0::2], crossings[1::2]):
                for x in range(max(0, math.ceil(left - 0.5)), min(self.width, math.ceil(right - 0.5))):
                    self.pixel(x, y, color)

    def line(self, x0: int, y0: int, x1: int, y1: int,
             color: tuple[int, int, int, int], thickness: int = 1) -> None:
        dx, dy = abs(x1 - x0), abs(y1 - y0)
        sx = 1 if x0 < x1 else -1
        sy = 1 if y0 < y1 else -1
        error = dx - dy
        while True:
            half = thickness // 2
            self.rect(x0 - half, y0 - half, x0 - half + thickness, y0 - half + thickness, color)
            if x0 == x1 and y0 == y1:
                return
            e2 = 2 * error
            if e2 > -dy:
                error -= dy
                x0 += sx
            if e2 < dx:
                error += dx
                y0 += sy


def png_chunk(kind: bytes, payload: bytes) -> bytes:
    crc = zlib.crc32(kind + payload) & 0xffffffff
    return struct.pack('>I', len(payload)) + kind + payload + struct.pack('>I', crc)


def encode_png(canvas: Canvas) -> bytes:
    rows = bytearray()
    stride = canvas.width * 4
    for y in range(canvas.height):
        rows.append(0)
        rows.extend(canvas.pixels[y * stride:(y + 1) * stride])
    header = struct.pack('>IIBBBBB', canvas.width, canvas.height, 8, 6, 0, 0, 0)
    return (b'\x89PNG\r\n\x1a\n' + png_chunk(b'IHDR', header)
            + png_chunk(b'IDAT', zlib.compress(bytes(rows), 9)) + png_chunk(b'IEND', b''))


def observatory_image() -> Canvas:
    width, height = 320, 180
    canvas = Canvas(width, height, (8, 15, 35, 255))
    top, bottom = (11, 19, 44), (50, 83, 116)
    for y in range(height):
        t = y / (height - 1)
        color = tuple(round(a + (b - a) * t) for a, b in zip(top, bottom)) + (255,)
        canvas.rect(0, y, width, y + 1, color)

    # Deterministic star map; no photographed, human, or third-party content.
    state = 0x5A17C0DE
    for _ in range(74):
        state = (1664525 * state + 1013904223) & 0xffffffff
        x = 8 + state % 304
        state = (1664525 * state + 1013904223) & 0xffffffff
        y = 5 + state % 92
        radius = 2 if state & 7 == 0 else 1
        canvas.ellipse(x, y, radius, radius, (205, 224, 255, 170 if radius == 1 else 220))

    # Moon and layered hills.
    for radius, alpha in ((39, 18), (33, 32), (28, 60)):
        canvas.ellipse(252, 46, radius, radius, (255, 208, 133, alpha))
    canvas.ellipse(252, 46, 21, 21, (255, 226, 172, 255))
    canvas.ellipse(244, 39, 4, 3, (233, 195, 146, 255))
    canvas.ellipse(260, 52, 3, 2, (233, 195, 146, 255))
    canvas.polygon([(-8, 128), (36, 98), (82, 121), (135, 91), (190, 122), (251, 95), (330, 127),
                    (330, 190), (-8, 190)], (48, 75, 103, 255))
    canvas.polygon([(-8, 145), (42, 119), (97, 143), (151, 113), (208, 144), (268, 119), (330, 146),
                    (330, 190), (-8, 190)], (33, 58, 80, 255))

    # Small observatory, authored from geometric forms.
    canvas.rect(119, 111, 201, 177, (19, 34, 51, 255))
    canvas.rect(124, 116, 196, 177, (38, 62, 80, 255))
    canvas.ellipse(116, 91, 44, 30, (18, 33, 50, 255))
    canvas.ellipse(120, 87, 39, 27, (58, 93, 119, 255))
    canvas.rect(121, 87, 198, 113, (58, 93, 119, 255))
    canvas.rect(150, 61, 154, 89, (248, 193, 117, 255))
    canvas.line(148, 60, 156, 60, (255, 225, 165, 255), 2)
    canvas.rect(136, 128, 146, 151, (242, 188, 110, 255))
    canvas.rect(169, 128, 179, 151, (242, 188, 110, 255))
    canvas.rect(152, 143, 167, 177, (14, 25, 40, 255))

    # Foreground silhouettes and low accent lights.
    canvas.polygon([(-5, 168), (52, 157), (91, 169), (128, 159), (170, 171), (218, 159), (273, 169),
                    (325, 157), (325, 185), (-5, 185)], (17, 34, 49, 255))
    for x, y in ((38, 158), (73, 166), (222, 163), (289, 157)):
        canvas.line(x, y, x, y - 11, (21, 48, 57, 255), 2)
        canvas.line(x, y - 7, x - 5, y - 11, (21, 48, 57, 255), 2)
        canvas.line(x, y - 5, x + 5, y - 10, (21, 48, 57, 255), 2)
    canvas.rect(0, 177, width, 180, (11, 24, 38, 255))
    return canvas


def courtyard_texture() -> Canvas:
    size = 128
    canvas = Canvas(size, size, (0, 0, 0, 255))
    # A seamless repeated slate mosaic. Each tile uses wrapped local coordinates.
    tile = 32
    for y in range(size):
        for x in range(size):
            tx, ty = x % tile, y % tile
            base = (61, 88, 101)
            edge_x, edge_y = min(tx, tile - 1 - tx), min(ty, tile - 1 - ty)
            edge = min(edge_x, edge_y)
            inset = 4 <= tx < tile - 4 and 4 <= ty < tile - 4
            if edge <= 1:
                shade = -16
            elif edge == 2:
                shade = -7
            elif inset:
                shade = 8 if (tx + ty) % 7 == 0 else 0
            else:
                shade = -4
            grain = ((edge_x * 17 + edge_y * 29 + (edge_x ^ edge_y) * 3) % 5) - 2
            canvas.pixel(x, y, tuple(max(0, min(255, c + shade + grain)) for c in base) + (255,))
    # Fine geometric veins repeat at tile boundaries.
    for offset in (8, 24):
        for origin in range(0, size, tile):
            canvas.line(origin + offset, origin + 3, origin + offset, origin + 7, (125, 151, 147, 190), 1)
    return canvas


def j12_scene_spec() -> dict:
    def shape(identifier, primitive, x, y, width, height, color, keys=None, asset=None):
        value = {"id": identifier, "primitive": primitive, "x": x, "y": y,
                 "width": width, "height": height, "keyframes": keys or []}
        if color is not None:
            value["color"] = color
        if asset:
            value["assetId"] = asset
        return value

    return {
        "width": 320, "height": 180, "background": "#0B132C",
        "fps": {"numerator": 24, "denominator": 1}, "frameCount": 48,
        "assets": [{"id": "observatory-image",
                    "artifactId": "REPLACE_WITH_OWNER_REGISTERED_ARTIFACT_ID",
                    "artifactVersionId": "REPLACE_WITH_OWNER_REGISTERED_OPAQUE_VERSION_ID"}],
        "shapes": [
            shape("landscape", "RASTER_ASSET", 0, 0, 320, 180, None, asset="observatory-image"),
            shape("orbiting-lantern", "ELLIPSE", 22, 55, 14, 14, "#FFE3A9",
                  [{"frame": 0, "x": 0, "y": 0, "scaleX": 1, "scaleY": 1, "opacity": 1,
                    "easing": "EASE_IN_OUT"},
                   {"frame": 24, "x": 86, "y": -23, "scaleX": 1.1, "scaleY": 1.1, "opacity": 0.75,
                    "easing": "EASE_IN_OUT"},
                   {"frame": 47, "x": 166, "y": 8, "scaleX": 0.7, "scaleY": 0.7, "opacity": 0.2,
                    "easing": "LINEAR"}]),
            shape("signal-star", "ELLIPSE", 52, 47, 5, 5, "#D4F2FF",
                  [{"frame": 0, "opacity": 0.2, "easing": "EASE_IN_OUT"},
                   {"frame": 20, "x": 8, "y": -8, "opacity": 1, "easing": "EASE_OUT"},
                   {"frame": 47, "x": 16, "y": -18, "opacity": 0.1, "easing": "LINEAR"}]),
            shape("observatory-beacon", "RECTANGLE", 151, 59, 4, 14, "#FFD080",
                  [{"frame": 0, "opacity": 0.35}, {"frame": 12, "opacity": 1},
                   {"frame": 24, "opacity": 0.35}, {"frame": 36, "opacity": 1},
                   {"frame": 47, "opacity": 0.35}]),
        ],
    }


def j12_template() -> dict:
    return {"requestId": "REPLACE_WITH_NEW_REQUEST_ID", "encoder": {"crf": 14}, "spec": j12_scene_spec()}


def j13_rig_geometry_spec() -> dict:
    return {
        "width": 320, "height": 180, "background": "#101828",
        "fps": {"numerator": 24, "denominator": 1}, "frameCount": 48,
        "coordinateFrame": {"handedness": "RIGHT_HANDED", "upAxis": "Y", "unit": "METRE"},
        "camera": {"position": [3.8, 2.8, 7.2], "lookAt": [0.0, 1.1, 0.0],
                   "verticalFovDegrees": 48, "near": 0.1, "far": 30.0},
        "bones": [
            {"id": "mast", "parent": None, "restPosition": [0.0, 0.0, 0.0], "tip": [0.0, 1.1, 0.0],
             "radius": 0.17, "color": "#D69A52", "maxDeviationDegrees": 45,
             "keyframes": [{"frame": 0, "rotation": {"axis": [0, 1, 0], "degrees": -4}},
                           {"frame": 47, "rotation": {"axis": [0, 1, 0], "degrees": 4}}]},
            {"id": "swing-arm", "parent": "mast", "restPosition": [0.0, 1.1, 0.0],
             "tip": [0.85, 0.0, 0.0], "radius": 0.11, "color": "#4E9FAE",
             "maxDeviationDegrees": 120,
             "keyframes": [{"frame": 0, "rotation": {"axis": [0, 0, 1], "degrees": -26}},
                           {"frame": 47, "rotation": {"axis": [0, 0, 1], "degrees": 38}}]},
            {"id": "lantern-arm", "parent": "swing-arm", "restPosition": [0.85, 0.0, 0.0],
             "tip": [0.55, 0.08, 0.0], "radius": 0.08, "color": "#E66C74",
             "maxDeviationDegrees": 140,
             "keyframes": [{"frame": 0, "rotation": {"axis": [0, 0, 1], "degrees": 25}},
                           {"frame": 47, "rotation": {"axis": [0, 0, 1], "degrees": -35}}]},
        ],
        "endEffector": {"bone": "lantern-arm", "offset": [0.55, 0.08, 0.0],
                        "markerRadius": 0.13, "color": "#FFD56B"},
        "floor": {"y": -0.5, "halfExtent": 3.0, "tiles": 6,
                  "colorA": "#71818C", "colorB": "#3E5663", "textureAssetId": "courtyard-tile"},
        "assets": [{"id": "courtyard-tile",
                    "artifactId": "REPLACE_WITH_OWNER_REGISTERED_ARTIFACT_ID",
                    "artifactVersionId": "REPLACE_WITH_OWNER_REGISTERED_OPAQUE_VERSION_ID"}],
    }


def j13_template() -> dict:
    return j13_operation_binding_template()


def j13_operation_binding_template() -> dict:
    return {
        "requestId": "REPLACE_WITH_NEW_REQUEST_ID",
        "projectRevision": {
            "projectId": "REPLACE_WITH_SERVER_ISSUED_PROJECT_ID",
            "revisionId": "REPLACE_WITH_CURRENT_HEAD_REVISION_ID",
        },
        "rigSpec": {
            "artifactId": "REPLACE_WITH_OWNER_REGISTERED_RIG_SPEC_ARTIFACT_ID",
            "versionId": "REPLACE_WITH_OWNER_REGISTERED_OPAQUE_RIG_SPEC_VERSION_ID",
        },
        "animationIntent": "Animate the supplied rig using its exact registered keyframes.",
        "encoder": {"crf": 14},
    }


def write_json(path: Path, value: dict) -> None:
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def main() -> None:
    artifacts = {
        "j12-observatory-scene.png": encode_png(observatory_image()),
        "j13-courtyard-tile.png": encode_png(courtyard_texture()),
    }
    for name, content in artifacts.items():
        (ROOT / name).write_bytes(content)
    templates = {
        "j12-animation-request.template.json": j12_template(),
        "j13-rig-render-request.template.json": j13_template(),
        "j13-operation-binding-request.template.json": j13_operation_binding_template(),
    }
    source_specs = {
        "j12-geometric-scene.spec.json": j12_scene_spec(),
        "j13-rig-geometry.spec.json": j13_rig_geometry_spec(),
    }
    for name, value in templates.items():
        write_json(ROOT / name, value)
    for name, value in source_specs.items():
        write_json(ROOT / name, value)
    generator_sha = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    roles = {
        "j12-observatory-scene.png": ("image/png", "Original nonhuman geometric scene image for a local J-12 animation source."),
        "j13-courtyard-tile.png": ("image/png", "Original seamless geometric surface texture for a local J-13 rig render source."),
        "j12-animation-request.template.json": ("application/json", "J-12 render request template; requires real registered artifact ID and opaque version substitutions."),
        "j13-rig-render-request.template.json": ("application/json", "J-13 DEV_ONLY local render request shape; requires a current project revision and exact registered rig-spec artifact/version."),
        "j13-operation-binding-request.template.json": ("application/json", "J-13 canonical P1 operation-binding request shape; requires server-issued current project/revision IDs and exact owner-registered rig-spec artifact/version. This records no-effect NOT_ADMITTED until source authority and operation admission are available."),
        "j12-geometric-scene.spec.json": ("application/json", "Original geometric 2D scene spec in the exact shape/keyframe format accepted by the J-12 render request path."),
        "j13-rig-geometry.spec.json": ("application/json", "Original three-joint 3D rig geometry spec in the exact bones/camera/floor format accepted by the J-13 render request path."),
    }
    artifact_entries = []
    for name, (media_type, role) in roles.items():
        content = (ROOT / name).read_bytes()
        artifact_entries.append({"path": name, "mediaType": media_type, "role": role,
                                 "bytes": len(content), "sha256": hashlib.sha256(content).hexdigest()})
    manifest = {
        "schemaVersion": "ghatana.media.reference-pack.geometry-animation.v1",
        "sourcePackId": "media-reference-pack.geometry-animation.v1",
        "scope": "LOCAL_DEV_SOURCE_CANDIDATES",
        "provenance": {
            "method": "Deterministic original geometric 2D scene, three-joint 3D rig geometry, illustration, and tile texture generated by this script.",
            "thirdPartyContent": "NONE",
            "humanLikeness": "NONE",
            "sourceRightsStatus": "NOT_PROVISIONED",
            "authorityBoundary": "These file hashes are not artifact-version IDs or a source-rights decision. Register exact files through the existing owner-authenticated DEV source-rights workflow before processing in the canonical journey.",
            "generator": "generate_pack.py",
            "generatorSha256": generator_sha,
        },
        "artifacts": artifact_entries,
    }
    write_json(ROOT / "manifest.json", manifest)
    texture = courtyard_texture()
    for y in range(texture.height):
        assert texture.pixels[(y * texture.width) * 4:(y * texture.width) * 4 + 4] == \
               texture.pixels[(y * texture.width + texture.width - 1) * 4:
                              (y * texture.width + texture.width) * 4]
    for x in range(texture.width):
        assert texture.pixels[x * 4:x * 4 + 4] == \
               texture.pixels[((texture.height - 1) * texture.width + x) * 4:
                              ((texture.height - 1) * texture.width + x) * 4 + 4]
    print(json.dumps({"pack": manifest["sourcePackId"],
                      "artifacts": [{"path": item["path"], "bytes": item["bytes"], "sha256": item["sha256"]}
                                    for item in manifest["artifacts"] if "sha256" in item]}, indent=2))


if __name__ == "__main__":
    main()
