# Open Images held-out development evaluation

Eight validation images and target classes distinct from the earlier pilot. Selection and thresholds were frozen before inference. Each image has a human-verified negative Person label and no positive human label among the checked classes. This does not establish that every possible human depiction is absent.

Images are distributed by Open Images CVDF under [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/). The distributor resized and re-encoded them. No further changes were made. Google LLC supplies the [Open Images annotations](https://storage.googleapis.com/openimages/web/factsfigures_v7.html) under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

## Image attribution

- `b3097e618ad7c428` — [Risparmiare su bollo ed assicurazione con un'auto ecologica! by Automobile Italia](https://www.flickr.com/photos/automobileitalia/17145320001)
- `a6c7d5a6f8255267` — [Breakfast with @fovemar @bjornjeffery @miriamolsson by Emil Ovemar](https://www.flickr.com/photos/eovemar/6268859286)
- `c1e3d0a2886a93c7` — [Paper Parasols Resting by Dorothy Thompson](https://www.flickr.com/photos/lunabazaar/5863692794)
- `aece65cdc2d9781b` — [The cinema room by Stephen Bowler](https://www.flickr.com/photos/50826080@N00/1259071963)
- `dde53ade42ccb8bb` — [Approaching FSS Alfa by Sir Mildred Pierce](https://www.flickr.com/photos/sirmildredpierce/39462444)
- `002f8241bd829022` — [Aug02_005 by Joel Dueck](https://www.flickr.com/photos/otherjoel/987060274)
- `bc052e81ba63c54b` — [exercise in learning my keys: masking the letters so i'm not tempted to look at them by jrgd](https://www.flickr.com/photos/jrgd/4890449528)
- `0f1ff2eae5a3c919` — [15.11.2009 10-19-53 Great Ocean Road - Blanket Bay Fishing Trip by Stephen Hucker](https://www.flickr.com/photos/hucker/4108216449)

## Evaluation

The manifest preserves the pilot’s 0.5 IoU, 0.5 micro-precision and 0.5 micro-recall floors. It scores one target class per image with one-to-one box matching. The exact model manifest, sidecar, runtime versions and image evidence are checked before the CPU run. The model loader verifies the pinned model files. This small development evaluation cannot establish calibrated confidence, tracking quality, generalization or production qualification.

Run once against the installed pinned model with `vision-venv/bin/python scripts/qualification/evaluate-open-images-vision-pilot.py --held-out --model-dir <florence-2-large>`. Offline source verification uses `scripts/qualification/open_images_license.py` with `verify_local` on this directory.

The recorded CPU run in `result-cpu.json` produced 4 true positives, 3 false positives and 6 false negatives. Micro-precision was 57.14% and micro-recall was 40%, so the unchanged 50% recall floor was not met. Peak resident memory was 5,297,448 KiB. This result grants no provider admission.
