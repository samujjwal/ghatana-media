# Open Images dog tracking development video

`video.mp4` is adapted from [0061 by Otwarte Klatki](https://www.flickr.com/photos/otwarteklatki/8194860560), distributed by Open Images CVDF under [CC BY 2.0](https://creativecommons.org/licenses/by/2.0/). The JPEG was resized, translated across four dark-canvas frames, and encoded as H.264. The source and publisher evidence are in the [development image pack](../open-images-vision-development-v1/license-admission.json).

`gold.json` contains transformed boxes from Google LLC's [Open Images V7 annotations](https://storage.googleapis.com/openimages/web/factsfigures_v7.html), licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The manifest records the source, frame geometry and exact file digests.

Rebuild with Pillow 12.1.1 and the FFmpeg binary identified in `manifest.json`. Use an empty output directory and compare the resulting files with the manifest digests.

```sh
python3 scripts/qualification/prepare-open-images-dog-tracking-dev.py --output-dir /tmp/open-images-dog-tracking-rebuild
```

The fixture is for local development evaluation of `vision.track`. It supplies no production or provider admission.
