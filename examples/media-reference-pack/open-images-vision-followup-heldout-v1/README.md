# Open Images Florence held-out evaluation

This set was selected before the Florence comparison. Images are distinct from the previous pilot and held-out sets. The two new sets also have no shared image IDs. Each image has a verified negative Person label and no positive checked human label. This does not establish the absence of every human depiction.

Open Images CVDF distributed the resized and re-encoded JPEGs under [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/). Google LLC supplies the [Open Images annotations](https://storage.googleapis.com/openimages/web/factsfigures_v7.html) under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Exact source, license, creator, box and image digests are in the manifest and license admission file.

## Image attribution

- `cbc8443a05cf29cc` — [Malcolm Manners](https://www.flickr.com/photos/mmmavocado/5989290539)
- `0e88bb0edb41c82c` — [Matt Johnson](https://www.flickr.com/photos/cornstalker/5505575747)
- `516a089e0750d8d5` — [tokyofoodcast](https://www.flickr.com/photos/tokyofoodcast/77055854)
- `c0818fa38d34f5cd` — [Brett](https://www.flickr.com/photos/11045073@N05/6717016505)
- `10dc868dcca25738` — [Antti T. Nissinen](https://www.flickr.com/photos/veisto/3530985327)
- `29de4e35add89b69` — [Deborah](https://www.flickr.com/photos/deborah_s_perspective/8469852035)
- `c8df8dacf9b9ba42` — [Jeremy Seitz](https://www.flickr.com/photos/somebox/7416821482)
- `826a1256e88e800c` — [Gordon Tarpley](https://www.flickr.com/photos/gordontarpley/4565310059)

## Evaluation

The comparison uses the same 0.5 IoU and 0.5 precision and recall floors as the earlier evaluation. Development compares generic detection with text conditioned detection. The latter is eligible for the held-out run only if it meets both floors and improves development recall. All boxes from the text conditioned query count as predictions for that query. The held-out run evaluates the selected mode once. No confidence calibration or production qualification is implied.

Run with the installed pinned vision environment and model directory.

```sh
python scripts/qualification/evaluate-open-images-vision-grounding.py --model-dir <florence-model-dir> --stage heldout
```

The development run did not select a qualifying mode or score cutoff. The held-out set has not been evaluated. Both runners reject a held-out run without a current qualifying development selection.
