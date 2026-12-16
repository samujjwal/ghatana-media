#!/usr/bin/env python3
"""Run a bounded, offline Florence pilot against independently annotated Open Images boxes.

This evaluates only the declared target class in each image. Florence's OD output has no
calibrated confidence scores, so this reports one operating point, not mAP or production admission.
"""
import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import resource
import time

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / 'examples/media-reference-pack/open-images-vision-pilot-v1'
HELD_OUT = ROOT / 'examples/media-reference-pack/open-images-vision-heldout-v1'
HELD_OUT_MANIFEST_SHA = 'b648995f099101b15e1c7871b909ac3f73a3a0d2b8cad7f49154a1bb2240bc85'
HELD_OUT_LICENSE_SHA = 'deeff0a993b1463f5968a61eb504c56ef3a1caf4930c40a38d29cf0855fba073'
SIDECAR_SHA = 'd51e10c7be87da800813dd311b9e862f4fe832177788e04a8b339838a8b47c3f'
MODEL_MANIFEST_SHA = '879a7da5d88ac4b651cf50275adf1673beaa6519e1a71e3e5a23513d82ec57aa'
HELD_OUT_RUNTIME = {'torch': '2.15.0+cu132', 'transformers': '5.23.0', 'pillow': '13.0.0',
                    'tokenizers': '0.23.3', 'safetensors': '0.8.0'}


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def box(value):
    if len(value) != 4 or not all(isinstance(v, (int, float)) and math.isfinite(v) for v in value):
        raise ValueError('INVALID_BOX')
    x1, y1, x2, y2 = value
    if not (0 <= x1 < x2 <= 1 and 0 <= y1 < y2 <= 1):
        raise ValueError('INVALID_BOX')
    return tuple(value)


def iou(a, b):
    overlap = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    area = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1])
    return overlap / (area - overlap) if overlap else 0.0


def score(annotations, predictions, threshold):
    if not 0 < threshold <= 1:
        raise ValueError('INVALID_IOU_THRESHOLD')
    truth, ignored = [], []
    for annotation in annotations:
        b = box(annotation['xyxy'])
        (ignored if any(annotation[k] for k in ('group', 'inside', 'depiction')) else truth).append(b)
    predicted = [box(p) for p in predictions]
    pairs = sorted(((iou(p, t), pi, ti) for pi, p in enumerate(predicted)
                    for ti, t in enumerate(truth)), reverse=True)
    matched_p, matched_t = set(), set()
    for overlap, pi, ti in pairs:
        if overlap < threshold:
            break
        if pi not in matched_p and ti not in matched_t:
            matched_p.add(pi)
            matched_t.add(ti)
    unmatched = [p for i, p in enumerate(predicted) if i not in matched_p]
    ignored_count = sum(any(iou(p, t) >= threshold for t in ignored) for p in unmatched)
    return {'truePositive': len(matched_p), 'falsePositive': len(unmatched) - ignored_count,
            'falseNegative': len(truth) - len(matched_t), 'ignoredPrediction': ignored_count}


def validate_pack(pack=PACK):
    manifest = json.loads((pack / 'manifest.json').read_text())
    if manifest.get('schemaVersion') != 'ghatana.media.open-images-vision-pilot.v1':
        raise ValueError('INVALID_MANIFEST')
    seen = set()
    for sample in manifest['samples']:
        image_id = sample['imageId']
        if (len(image_id) != 16 or any(c not in '0123456789abcdef' for c in image_id)
                or image_id in seen or sample['file'] != image_id + '.jpg'):
            raise ValueError('INVALID_IMAGE_ID')
        seen.add(image_id)
        path = pack / sample['file']
        if path.is_symlink() or path.stat().st_size != sample['sizeBytes'] or digest(path) != sample['sha256']:
            raise ValueError('IMAGE_DIGEST_MISMATCH')
        for annotation in sample['boxes']:
            box(annotation['xyxy'])
    if not 1 <= len(seen) <= 16:
        raise ValueError('INVALID_SAMPLE_COUNT')
    return manifest


def held_out_preflight(model_dir):
    import open_images_license
    if (digest(HELD_OUT / 'manifest.json') != HELD_OUT_MANIFEST_SHA
            or digest(HELD_OUT / 'license-admission.json') != HELD_OUT_LICENSE_SHA
            or digest(ROOT / 'tools/model-runtimes/vision/vision_sidecar.py') != SIDECAR_SHA
            or digest(model_dir / 'ghatana-model-manifest.json') != MODEL_MANIFEST_SHA):
        raise ValueError('HELD_OUT_BINDING_MISMATCH')
    open_images_license.verify_local(HELD_OUT)
    manifest = validate_pack(HELD_OUT)
    pilot = validate_pack(PACK)
    if (len(manifest['samples']) != 8 or manifest['evaluation'] != pilot['evaluation']
            or {s['imageId'] for s in manifest['samples']}.intersection(s['imageId'] for s in pilot['samples'])
            or {s['targetLabel'].casefold() for s in manifest['samples']}.intersection(
                s['targetLabel'].casefold() for s in pilot['samples'])):
        raise ValueError('HELD_OUT_NOT_DISTINCT')
    return manifest


def run(model_dir, *, held_out=False):
    pack = HELD_OUT if held_out else PACK
    manifest = held_out_preflight(model_dir) if held_out else validate_pack(pack)
    local_manifest = json.loads((model_dir / 'ghatana-model-manifest.json').read_text())
    model = manifest['model']
    if (local_manifest['modelId'] != model['id'] or local_manifest['revision'] != model['revision']
            or local_manifest['fileSetSha256'] != model['fileSetSha256']):
        raise ValueError('MODEL_IDENTITY_MISMATCH')
    os.environ['HF_HUB_OFFLINE'] = '1'
    os.environ['TRANSFORMERS_OFFLINE'] = '1'
    import torch
    from PIL import Image
    if held_out:
        import PIL, safetensors, tokenizers, transformers
        versions = {'torch': torch.__version__, 'transformers': transformers.__version__, 'pillow': PIL.__version__,
                    'tokenizers': tokenizers.__version__, 'safetensors': safetensors.__version__}
        if versions != HELD_OUT_RUNTIME:
            raise ValueError('HELD_OUT_RUNTIME_MISMATCH')
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    path = ROOT / 'tools/model-runtimes/vision/vision_sidecar.py'
    spec = importlib.util.spec_from_file_location('media_vision_sidecar', path)
    sidecar = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sidecar)
    engine = sidecar.Engines(str(model_dir), '', 'cpu', 0)
    results = []
    totals = dict.fromkeys(('truePositive', 'falsePositive', 'falseNegative', 'ignoredPrediction'), 0)
    threshold = manifest['evaluation']['iouThreshold']
    for sample in manifest['samples']:
        with Image.open(pack / sample['file']) as image:
            image = image.convert('RGB')
            width, height = image.size
            start = time.monotonic()
            result = engine.analyze(image, ['detect'], 256)['detect']
            elapsed = time.monotonic() - start
        boxes, labels = result['bboxes'], result['labels']
        if len(boxes) != len(labels):
            raise ValueError('INCONSISTENT_MODEL_OUTPUT')
        predictions = []
        for bounds, label in zip(boxes, labels):
            if label.strip().casefold() == sample['targetLabel'].casefold():
                predictions.append([float(bounds[0]) / width, float(bounds[1]) / height,
                                    float(bounds[2]) / width, float(bounds[3]) / height])
        counts = score(sample['boxes'], predictions, threshold)
        for key in totals:
            totals[key] += counts[key]
        results.append({'imageId': sample['imageId'], 'targetLabel': sample['targetLabel'],
                        'targetPredictions': predictions, 'seconds': round(elapsed, 3), **counts})
    tp, fp, fn = (totals[k] for k in ('truePositive', 'falsePositive', 'falseNegative'))
    precision = tp / (tp + fp) if tp + fp else None
    recall = tp / (tp + fn) if tp + fn else None
    policy = manifest['evaluation']
    passed = (precision is not None and recall is not None
              and precision >= policy['minimumMicroPrecision'] and recall >= policy['minimumMicroRecall'])
    return {'schemaVersion': ('ghatana.media.open-images-vision-heldout-result.v1' if held_out
                              else 'ghatana.media.open-images-vision-pilot-result.v1'),
            'manifestSha256': digest(pack / 'manifest.json'), 'model': model,
            'device': 'CPU', 'torchVersion': torch.__version__, 'samples': results, 'counts': totals,
            'microPrecision': precision, 'microRecall': recall,
            ('developmentThresholdsMet' if held_out else 'pilotThresholdsMet'): passed,
            'peakRssKiB': resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            'qualification': ('HELD_OUT_DEV_ONLY_NOT_PRODUCTION_QUALIFICATION' if held_out
                              else 'PILOT_ONLY_NOT_PRODUCTION_QUALIFICATION'),
            **({'sidecarSha256': SIDECAR_SHA, 'modelManifestSha256': MODEL_MANIFEST_SHA,
                'licenseEvidenceSha256': HELD_OUT_LICENSE_SHA, 'precisionConfidence': 'UNAVAILABLE',
                'runtimeVersions': versions, 'computeDtype': 'float32'} if held_out else {})}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model-dir', type=Path, required=True)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--held-out', action='store_true', help='evaluate the frozen distinct development set')
    args = parser.parse_args()
    result = json.dumps(run(args.model_dir, held_out=args.held_out), indent=2, allow_nan=False) + '\n'
    if args.output:
        args.output.write_text(result)
    else:
        print(result, end='')
