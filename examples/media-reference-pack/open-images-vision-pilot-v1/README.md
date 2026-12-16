# Open Images vision pilot

Four non-person validation images with independent Open Images bounding boxes. The JPEGs come from the CVDF validation distribution. Each original Flickr page was checked for the listed CC BY 2.0 license. The downloaded originals were also visually compared with the distributed JPEGs. Source URLs, exact JPEG hashes, box flags and upstream annotation hashes are in `manifest.json`.

Image attribution

- `00a36f96e31731c4` — *Untitled*, Johan Larsson, [original](https://www.flickr.com/photos/johanl/8289365270)
- `02d3d8579d152a67` — *Charles and Ray Eames Exhitbit*, Tracy Hunter, [original](https://www.flickr.com/photos/tracyhunter/21478594763)
- `097d056ffa82fced` — *Vulcan church*, Cinty Ionescu, [original](https://www.flickr.com/photos/10752848@N07/15205925462)
- `06070528d72660ea` — *new summertime ride*, mazaletel, [original](https://www.flickr.com/photos/meg-z/5708252159)

Images use [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/). CVDF resized and re-encoded the distributed images. The pack makes no further image changes. Bounding-box annotations are from Google LLC's [Open Images](https://storage.googleapis.com/openimages/web/factsfigures_v7.html), licensed [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The selected rows are transcribed into normalized boxes in the manifest.

`license-admission.json` binds three images to their individual Flickr license and creator metadata, distributed bytes, annotation rows and explicit human-verified Person-negative labels. The fourth image has no explicit Person-negative label and is excluded from the catalog. The three catalog entries permit local `vision.analyze` processing only. These entries do not qualify the model or establish absence of every possible human depiction.

Verify the frozen evidence offline or refresh it from the pinned upstream metadata and individual publisher pages.

```sh
python3 scripts/qualification/open_images_license.py
python3 scripts/qualification/open_images_license.py --refresh-upstream
python3 -m unittest discover -s scripts/qualification -p test_open_images_license.py
```

Run the pinned local CPU model with the existing vision runtime.

```sh
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  scripts/qualification/evaluate-open-images-vision-pilot.py \
  --model-dir ~/.local/share/ghatana-media/models/florence-2-large
python3 -m unittest discover -s scripts/qualification -p test_open_images_vision_pilot.py
```

`pilot-result-cpu.json` records the measured run. It failed the predeclared precision threshold. These four images cannot establish generalization, calibrated confidence, video tracking quality or production qualification. The evaluation matches only each image's declared target class and counts duplicate detections as false positives. Group, inside and depiction boxes are excluded using the matching rule in the manifest. No confidence scores are supplied by Florence's detection output.
