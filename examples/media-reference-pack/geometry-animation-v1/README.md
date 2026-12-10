# Geometry animation source pack v1

This pack contains original, algorithmically generated nonhuman source material for local J-12 and J-13 development:

- `j12-geometric-scene.spec.json` is an editable 2D scene using the exact `width`, `height`, `fps`, `frameCount`, `assets`, `shapes`, primitive, and keyframe fields accepted by the J-12 animation render request.
- `j12-observatory-scene.png` is the raster scene asset referenced by that spec.
- `j13-rig-geometry.spec.json` is the original three-joint rig geometry in the exact coordinate-frame, camera, bones, end-effector, floor, and asset fields accepted by the J-13 DEV rig renderer. The current J-13 input is this typed rig specification; it does not import a mesh file. The render path produces local DEV MP4 and GLB artifacts.
- `j13-courtyard-tile.png` is the seamless floor texture referenced by the rig spec.
- `j12-animation-request.template.json` wraps the scene spec in the J-12 request shape.
- `j13-rig-render-request.template.json` uses the J-13 DEV renderer request shape: server-issued current project/revision IDs, exact registered rig-spec artifact and opaque version ID, animation intent, and encoder settings. It produces local DEV artifacts and does not create a canonical P1 job.
- `j13-operation-binding-request.template.json` uses the same exact source identity for the separate canonical operation-binding route. It records source-linked P1 stages as `NOT_ADMITTED` without rendering until current operation authority and a durable canonical job store are available. The rig spec and exact texture artifact/version refs are registered separately and included in the current project revision; file hashes are integrity values, not version IDs.

Regenerate the images, specs, request templates, and exact source hashes with:

```sh
python3 examples/media-reference-pack/geometry-animation-v1/generate_pack.py
```

The files contain no human likeness or third-party content. `manifest.json` records `sourceRightsStatus: NOT_PROVISIONED`. The SHA-256 values identify these generated file bytes; they are not canonical artifact-version IDs or source-rights grants. Before either J-13 request, register the exact rig spec and texture through the existing owner-authenticated source workflow, include those exact versions in a current project revision, and replace the templates' server-issued project/revision and artifact/version placeholders. No rights, approval, profile admission, or journey completion is implied by this pack.
