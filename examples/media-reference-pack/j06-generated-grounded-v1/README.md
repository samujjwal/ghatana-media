# J-06 generated grounded source

This 15-second development source contains original programmatic geometric shapes, printed text and three synthetic stock-voice utterances. It contains no filmed people or voice cloning. The manifest records the exact video and PCM hashes, frame boxes, text, source PCM sample intervals, generator and tool hashes, and the pinned Kokoro voice files. The MP4 is H.264/AAC, 640 × 360 at 24 fps. The source WAV is mono 24 kHz PCM.

Voice synthesis used [Kokoro-82M](https://huggingface.co/hexgrad/Kokoro-82M/tree/f3ff3571791e39611d31c381e3a41a3af07b4987), © hexgrad, [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0), stock voice `af_heart`. The selected model and voice files are not distributed in this pack. The model's license is not an individual consent assertion. The visual font is DejaVu Sans Bold, and the generator pins its local file digest.

The frame boxes and text are authored independently of the vision model. Speech intervals identify the exact synthesized source samples, not independent verification of spoken words. Verify actual decoded audio, OCR, detection and citations in the consuming journey. Runtime rights, model qualification and the authenticated source registration remain separate.

Run the integrity and decode checks from the repository root.

```sh
python3 -m unittest discover -s examples/media-reference-pack -p test_j06_generated_grounded.py
```

To regenerate into a new directory, use the vision Python environment for Pillow, the installed Kokoro Python environment, and the pinned font and FFmpeg binaries shown in the manifest. Synthesis may vary by runtime, so the checked-in byte hashes remain the authority for this source.

```sh
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  examples/media-reference-pack/prepare-j06-generated-grounded.py \
  --model-dir ~/.local/share/ghatana-media/models/kokoro-82m \
  --kokoro-python ~/.local/share/ghatana-media/runtimes/kokoro-venv/bin/python \
  --font /usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf \
  --ffmpeg /usr/bin/ffmpeg --output /tmp/j06-generated-grounded-v1
```
