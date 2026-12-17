# Open Images Florence development evaluation

This set was selected before the Florence comparison. Images are distinct from the previous pilot and held-out sets. The two new sets also have no shared image IDs. Each image has a verified negative Person label and no positive checked human label. This does not establish the absence of every human depiction.

Open Images CVDF distributed the resized and re-encoded JPEGs under [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/). Google LLC supplies the [Open Images annotations](https://storage.googleapis.com/openimages/web/factsfigures_v7.html) under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Exact source, license, creator, box and image digests are in the manifest and license admission file.

## Image attribution

- `bc7b4740914995e2` — [SuperChickenPerson](https://www.flickr.com/photos/25772888@N05/2450638865)
- `268f2cec5f170637` — [Otwarte Klatki](https://www.flickr.com/photos/otwarteklatki/8194860560)
- `74fda9f7b64734dd` — [Brian Mortimer](https://www.flickr.com/photos/47802536@N08/8283558985)
- `0c252a0b60735372` — [shankar s.](https://www.flickr.com/photos/shankaronline/16313261301)

## Evaluation

The comparison uses the same 0.5 IoU and 0.5 precision and recall floors as the earlier evaluation. Development compares generic detection with text conditioned detection. The latter is eligible for the held-out run only if it meets both floors and improves development recall. All boxes from the text conditioned query count as predictions for that query. The held-out run evaluates the selected mode once. No confidence calibration or production qualification is implied.

Run with the installed pinned vision environment and model directory.

```sh
python scripts/qualification/evaluate-open-images-vision-grounding.py --model-dir <florence-model-dir> --stage development
```

The recorded CPU run produced 0 true positives, 9 false positives and 6 false negatives with generic detection. Text conditioned detection produced 3 true positives, 10 false positives and 3 false negatives. A second run ranked boxes by mean location-token log probability. No cutoff met both original floors, so no mode or cutoff was selected and the follow-up held-out set remains unused. These results do not qualify the model.

```sh
python scripts/qualification/evaluate-open-images-vision-ranked.py --model-dir <florence-model-dir> --stage development
```
