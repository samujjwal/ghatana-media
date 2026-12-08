# Geometry animation source pack v1

This pack contains original, algorithmically generated nonhuman source material for local J-12 and J-13 development:

- `j12-geometric-scene.spec.json` is an editable 2D scene using the exact `width`, `height`, `fps`, `frameCount`, `assets`, `shapes`, primitive, and keyframe fields accepted by the J-12 animation render request.
- `j12-observatory-scene.png` is the raster scene asset referenced by that spec.
- `j13-rig-geometry.spec.json` is the original three-joint rig geometry in the exact coordinate-frame, camera, bones, end-effector, floor, and asset fields accepted by the J-13 rig render request. The current J-13 input is this typed rig specification; it does not import a mesh file. The render path produces the GLB output.
- `j13-courtyard-tile.png` is the seamless floor texture referenced by the rig spec.
- The two `*.template.json` files wrap the corresponding spec in the existing route request shape.

Regenerate the images, specs, request templates, and exact source hashes with:

```sh
python3 examples/media-reference-pack/geometry-animation-v1/generate_pack.py
```

The files contain no human likeness or third-party content. `manifest.json` records `sourceRightsStatus: NOT_PROVISIONED`. The SHA-256 values identify these generated file bytes; they are not canonical artifact-version IDs or source-rights grants. Before a canonical journey run, upload the exact files to the DEV artifact store, complete the existing owner-authenticated source-rights workflow, and replace each placeholder with the returned artifact ID and opaque version ID. No rights, approval, profile admission, or journey completion is implied by this pack.
