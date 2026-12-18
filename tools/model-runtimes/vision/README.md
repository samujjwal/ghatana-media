# Local vision and multimodal model runtime

Owner decision, 2026-11-14 (verbatim): "Local open models (Recommended): Whisper large-v3-turbo via whisper.cpp for
speech-to-text (MIT). Kokoro-82M for text-to-speech (Apache-2.0, no voice cloning). Florence-2 for vision (MIT).
Qwen2.5-VL-7B for multimodal (Apache-2.0). Media stays on this machine, with no per-use cost." and "we will abide by all
license requirements."

This directory holds only code. Weights, the Python environment and manifests live outside the repository and are never
committed: `~/.local/share/ghatana-media/models/<name>/` and `~/.local/share/ghatana-media/runtimes/vision-venv/`.

| Model | Source (pinned revision) | SPDX | Runtime |
| --- | --- | --- | --- |
| Florence-2-large | `florence-community/Florence-2-large` `4271c66b88cdbc05735372ec13b2360108de5317` (transformers-native conversion of Microsoft's model; no remote code) | MIT | transformers, fp16 |
| Qwen2.5-VL-7B-Instruct | `Qwen/Qwen2.5-VL-7B-Instruct` `cc594898137f460bfe9f0759e9844b3ce807cfb5` | Apache-2.0 | transformers + bitsandbytes nf4 (about 7.6 GB VRAM) |

A GGUF/llama.cpp route was not used: it would need a CUDA toolchain (`nvcc` is not installed on the reference host);
the transformers 4-bit path is the robust option there.

## Install (operator, once)

```bash
uv venv --python 3.12 ~/.local/share/ghatana-media/runtimes/vision-venv
uv pip install --python ~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  torch torchvision transformers accelerate bitsandbytes pillow safetensors
# Download the two model repositories at the revisions above into
#   ~/.local/share/ghatana-media/models/florence-2-large/
#   ~/.local/share/ghatana-media/models/qwen2.5-vl-7b-instruct/
# READ each LICENSE / model card first. Proceed only if Florence-2 is MIT and Qwen2.5-VL-7B-Instruct is Apache-2.0.
# Qwen's repository has no LICENSE file: keep the Apache-2.0 text from github.com/QwenLM/Qwen2.5-VL beside the weights.
python3 tools/model-runtimes/vision/make_manifest.py --model-dir <dir> --model-id <id> --role VISION|MULTIMODAL_QA ...
```

`make_manifest.py` hashes what is on disk (and refuses if a file differs from an upstream-published digest you pass with
`--upstream-sha256`), then writes `ghatana-model-manifest.json` (schema: `../schemas/local-model-manifest.schema.json`,
template: `../schemas/local-model-manifest.template.json`). The Java host and the sidecar both refuse a model whose files
do not match its manifest.

## Run

```bash
GHATANA_VISION_SIDECAR_TOKEN=<random >= 24 chars> \
  ~/.local/share/ghatana-media/runtimes/vision-venv/bin/python -I tools/model-runtimes/vision/vision_sidecar.py \
  --port 18765 --models-root ~/.local/share/ghatana-media/models [--preload]
```

It binds 127.0.0.1 only and requires `Authorization: Bearer <token>`. Then start the Media launcher with
`MEDIA_LOCAL_VISION_MODELS_ROOT`, `MEDIA_LOCAL_VISION_SIDECAR_URL=http://127.0.0.1:18765` and
`MEDIA_LOCAL_VISION_SIDECAR_TOKEN` (see `docs/surfaces/launcher/README.md`). The first Qwen request also loads the model
(about 90 s including digest verification; set `MEDIA_LOCAL_MODEL_DIGEST_CACHE` to a file path to reuse digests of
unchanged files, keyed by size, mtime and inode, across restarts, or start with `--preload` / warm up from the host);
GPU latency depends on the host. Keep VRAM modest on shared GPUs: Florence-2
about 1.5 GB, Qwen2.5-VL 4-bit about 6 GB.

For the isolated managed CPU target, the default is `nf4` with a 20 GiB memory ceiling. On hosts without the
AVX512BF16 bitsandbytes kernel, an operator may select `MEDIA_DEV_QWEN_CPU_PROFILE=fp32` and
`MEDIA_DEV_QWEN_MEMORY_LIMIT=48g` in the private target environment. The managed worker remains limited to 6 CPUs,
with six OpenMP and MKL threads. FP32 loads the same pinned local weights in native precision and requires sufficient
host memory. Other profile and memory combinations are refused. The sidecar reports the actual execution profile in
question and translation results. Measure latency and memory on the selected host before claiming qualification.
An isolated Linux subprocess can additionally use `--qwen-address-space-gib 48` with the FP32 CPU profile. This
limits virtual address space, including mappings, and can reject allocations before resident memory reaches 48 GiB.

## Request cancellation

The Java loopback client assigns each inference a canonical UUID in `X-Ghatana-Operation-Id`. An authenticated
`DELETE /v1/operations/<uuid>` requests cancellation of that active operation and returns `202 CANCEL_REQUESTED`;
unknown or already-finished IDs return `404`, and an ID already in use is rejected with `409`. Calls without the
header remain compatible. On a timeout or lost response the client sends the DELETE asynchronously and still reports
the original outcome as timed out/unknown. Cancellation is cooperative: it is checked while waiting for the serialized
engine and between model generation steps, but cannot instantly interrupt a model load or native/GPU kernel. The
sidecar suppresses a partial result if cancellation wins the completion race. No hard process termination or model
quality claim follows from this mechanism.

Run the model-free protocol tests with `pnpm test:vision-sidecar-cancellation`. They use synthetic engines and a
loopback HTTP server; they do not download weights or qualify real inference.

## Licence obligations

See `THIRD_PARTY_NOTICES.md` (MIT notice for Florence-2; Apache-2.0 for Qwen2.5-VL, with the nf4 quantization applied in
memory so the on-disk weights are unmodified). Florence-2 scene text is its own OCR task and is not the Document
Intelligence OCR gateway. No accuracy or quality claim is made for either model.

## Grounding DINO candidate

The opt-in DEV launcher can register the frozen single-class detector through
`MEDIA_DEV_GROUNDING_DINO_URL`, `MEDIA_DEV_GROUNDING_DINO_TOKEN`, and
`MEDIA_DEV_GROUNDING_DINO_TARGET_CLASS`. Supply the loopback origin and the token
of a separately supervised `grounding_dino_sidecar.py` process. The target must
be in the pinned candidate vocabulary. The provider remains ineligible for
production and still uses canonical source authorization and attempt fencing.

The separate `IDEA-Research/grounding-dino-tiny` candidate is pinned in
`config/qualification/grounding-dino-tiny-candidate.v1.json`. The publisher declares Apache-2.0.
The file hashes cover the model, tokenizer, configuration and model card. Keep the model card and
provide the Apache-2.0 license and applicable notices when redistributing the weights.

Use a new directory outside the checkout and the existing vision runtime. The preparation command
downloads only the pinned public files and verifies each digest before publishing the directory.

```bash
python3 scripts/qualification/prepare-grounding-dino.py --model-dir /path/to/new/grounding-dino-tiny
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  scripts/qualification/evaluate-open-images-grounding-dino.py \
  --model-dir /path/to/new/grounding-dino-tiny --stage development
```

The evaluator uses the same fixed vocabulary for every image and scores only independently
annotated target classes. It selects a threshold on the disjoint development pack using the
unchanged precision, recall and IoU floors. Run `--stage heldout` once only when a threshold was
selected. An interrupted held-out run leaves a marker to prevent an unrecorded retry. The results
do not establish precision on unannotated classes, tracking quality, or provider admission.
Florence results and its existing runtime binding remain unchanged.

The separately bound single-query experiment accepts one requested class per image. Run its development evaluation
with the same pinned model directory and runtime.

```bash
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  scripts/qualification/evaluate-open-images-grounding-dino-single-query.py \
  --model-dir /path/to/new/grounding-dino-tiny
```

Its recorded development result did not meet the joint precision and recall floors. No holdout inference or
provider promotion was performed.

The tiled query experiment adds four overlapping crops, maps their boxes to the source image, removes detections
cut by internal edges, and applies nonmaximum suppression to the crops and pinned full-frame predictions. Run it with
the same pinned model directory.

```bash
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  scripts/qualification/evaluate-open-images-grounding-dino-tiled-query.py \
  --model-dir /path/to/new/grounding-dino-tiny
```

The development result also missed the joint floors. Its saved crop predictions and bounds permit independent
recomputation. No holdout inference was performed.

The capped single-query candidate applies deterministic overlap suppression and returns at most two
results for one requested class. Its frozen development selection can be recomputed from the saved
single-query predictions without running inference.

```bash
python3 scripts/qualification/evaluate-open-images-grounding-dino-capped-query.py --stage development
~/.local/share/ghatana-media/runtimes/vision-venv/bin/python \
  scripts/qualification/evaluate-open-images-grounding-dino-capped-query.py \
  --model-dir /path/to/new/grounding-dino-tiny --stage heldout
```

The recorded development result was 50% precision and 50% recall at IoU 0.50. The single held-out
run measured 63.64% precision and 87.5% recall over eight images. Its start marker prevents a silent
retry. These measurements cover requested target classes and do not establish tracking or production
provider admission.

## Frozen Grounding DINO development worker

`grounding_dino_sidecar.py` uses the existing loopback sidecar process and bearer
authentication. Pass the directory containing the exact pinned model files as
`--models-root`. The worker verifies the candidate and runtime digests before
loading, restricts the CPU thread count and address space, and permits one
inference at a time. Each request specifies one class from the frozen candidate
vocabulary. The adapter fixes the threshold and overlap suppression and returns
at most two source-coordinate boxes.

The Java `GroundingDinoDetector.developmentProvider()` is explicitly
production-ineligible. The worker's process limits do not establish OCI
cgroup, OOM, PID, deadline or production-host qualification. The authenticated
sidecar supports cooperative cancellation, which cannot interrupt an in-progress
native inference step.

The no-model worker tests run with
`python3 -m unittest -v test_grounding_dino_sidecar` from this directory.
The opt-in Java smoke test `GroundingDinoSidecarRealIT` requires
`MEDIA_DINO_SMOKE_REPO`, `MEDIA_DINO_SMOKE_PYTHON` and
`MEDIA_DINO_SMOKE_MODEL_DIR`. It uses one licensed development image and never
reads the held-out set.

## Isolated DEV OCI inference

The separate one-request OCI runner exercises the frozen model and capped
selection in a read-only, network-disabled Linux amd64 container. It uses the
CPU PyTorch wheel, so its runtime identity differs from the frozen CUDA-build
CPU evaluation. It carries no quality or production qualification. The runner
checks the container configuration before starting and removes only its own
identified container. It limits memory to 4 GiB, CPU to two cores, PIDs to 64,
file descriptors to 128, and input, output and elapsed time. Source and model
mounts are read-only. The worker verifies the pinned model files.

Build the image without a build context and use its immutable local image ID.
The request JSON uses the same `imageBase64`, `tasks`, `targetClasses` and
`maxNewTokens` fields as the sidecar.

```bash
docker build --platform=linux/amd64 -t media-dino-dev:local - < tools/model-runtimes/vision/grounding-dino-oci.Dockerfile
image=$(docker image inspect --format '{{.Id}}' media-dino-dev:local)
python3 scripts/qualification/run-grounding-dino-oci.py \
  --image "$image" --model-dir /path/to/pinned/grounding-dino-tiny --request /path/to/request.json
```

This qualification runner uses Docker directly. The separate DEV Media binding
uses the protected OCI broker with an allowlisted image, broker-owned pinned
model and app trees, authenticated peer requests and durable nonce replay
protection. See [the Vision service setup](../../../modules/vision/vision-service/README.md#dev-grounding-dino-through-the-protected-oci-broker).
The broker bounds execution and cleans up its worker on timeout. Caller
disconnect does not currently provide an explicit cancellation operation.
