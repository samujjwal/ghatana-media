#!/usr/bin/env python3
"""Compare Florence detection modes on development data, then evaluate one frozen candidate."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import resource
import time

import open_images_license

ROOT = Path(__file__).resolve().parents[2]
PACKS = ROOT / 'examples/media-reference-pack'
DEVELOPMENT = PACKS / 'open-images-vision-development-v1'
HELD_OUT = PACKS / 'open-images-vision-followup-heldout-v1'
PINS = {
    'development': ('3051f22bfaa647a04db13f1635c2e79cbcd5a97158180eeeaa949cb2ce7a3243',
                    'cac2f1137aec8e83ddbfe090a8ecb573c6a33661632a665e7ed30479e7598980'),
    'heldout': ('be89ee2d704d636a0d2f2f89d162727e20308ed753b37a60e08c61473ca5b68a',
               '824543147b9f9a42c0aef6fd9670f16827ef35790a0e8bed73642b315d1a6f43'),
}
SPEC = importlib.util.spec_from_file_location('vision_evaluation', Path(__file__).with_name('evaluate-open-images-vision-pilot.py'))
evaluation = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(evaluation)
QUERY = '<OPEN_VOCABULARY_DETECTION>'


def preflight(model_dir):
    if (evaluation.digest(ROOT / 'tools/model-runtimes/vision/vision_sidecar.py') != evaluation.SIDECAR_SHA
            or evaluation.digest(model_dir / 'ghatana-model-manifest.json') != evaluation.MODEL_MANIFEST_SHA):
        raise ValueError('MODEL_OR_SIDECAR_BINDING_MISMATCH')
    seen = set()
    for pack in (evaluation.PACK, evaluation.HELD_OUT, DEVELOPMENT, HELD_OUT):
        manifest = evaluation.validate_pack(pack)
        if pack in (DEVELOPMENT, HELD_OUT):
            stage = 'development' if pack == DEVELOPMENT else 'heldout'
            if tuple(evaluation.digest(pack / name) for name in ('manifest.json', 'license-admission.json')) != PINS[stage]:
                raise ValueError('FROZEN_PACK_BINDING_MISMATCH')
            open_images_license.verify_local(pack)
        ids = {sample['imageId'] for sample in manifest['samples']}
        if ids & seen:
            raise ValueError('EVALUATION_SETS_OVERLAP')
        seen.update(ids)
    dev = json.loads((DEVELOPMENT / 'manifest.json').read_text())
    held = json.loads((HELD_OUT / 'manifest.json').read_text())
    if dev['model'] != held['model'] or dev['evaluation'] != held['evaluation']:
        raise ValueError('EVALUATION_POLICY_MISMATCH')
    return dev, held


def summarize(samples, policy):
    keys = ('truePositive', 'falsePositive', 'falseNegative', 'ignoredPrediction')
    counts = {key: sum(sample[key] for sample in samples) for key in keys}
    tp, fp, fn = (counts[key] for key in keys[:3])
    precision = tp / (tp + fp) if tp + fp else None
    recall = tp / (tp + fn) if tp + fn else None
    passed = (precision is not None and recall is not None and precision >= policy['minimumMicroPrecision']
              and recall >= policy['minimumMicroRecall'])
    return {'counts': counts, 'microPrecision': precision, 'microRecall': recall, 'thresholdsMet': passed}


def predict_query(engine, image, target):
    import torch
    model, processor, dtype = engine.load_florence()
    inputs = processor(text=QUERY + target, images=image, return_tensors='pt')
    inputs = {k: v.to(engine.device, dtype) if v.is_floating_point() else v.to(engine.device) for k, v in inputs.items()}
    with torch.inference_mode():
        ids = model.generate(**inputs, max_new_tokens=256, num_beams=3, do_sample=False,
                             stopping_criteria=engine._stopping_criteria(None))
    text = processor.batch_decode(ids, skip_special_tokens=False)[0]
    parsed = processor.post_process_generation(text, task=QUERY, image_size=image.size)[QUERY]
    # Florence can return polygons for this task. This evaluation only measures boxes.
    if parsed['polygons']:
        raise ValueError('QUERY_RETURNED_POLYGONS')
    return parsed['bboxes'], parsed['bboxes_labels']


def evaluate(model_dir, stage):
    dev, held = preflight(model_dir)
    pack, manifest = (DEVELOPMENT, dev) if stage == 'development' else (HELD_OUT, held)
    prior_sha = None
    if stage == 'heldout':
        prior = DEVELOPMENT / 'result-cpu.json'
        result = json.loads(prior.read_text())
        if (result['runnerSha256'] != evaluation.digest(Path(__file__))
                or result['manifestSha256'] != PINS['development'][0] or result['selectedMode'] != 'query'):
            raise ValueError('DEVELOPMENT_SELECTION_NOT_CURRENT')
        prior_sha = evaluation.digest(prior)
    os.environ['HF_HUB_OFFLINE'] = os.environ['TRANSFORMERS_OFFLINE'] = '1'
    import torch, PIL, safetensors, tokenizers, transformers
    versions = {'torch': torch.__version__, 'transformers': transformers.__version__, 'pillow': PIL.__version__,
                'tokenizers': tokenizers.__version__, 'safetensors': safetensors.__version__}
    if versions != evaluation.HELD_OUT_RUNTIME:
        raise ValueError('RUNTIME_VERSION_MISMATCH')
    local_model = json.loads((model_dir / 'ghatana-model-manifest.json').read_text())
    model = manifest['model']
    if (local_model['modelId'], local_model['revision'], local_model['fileSetSha256']) != (
            model['id'], model['revision'], model['fileSetSha256']):
        raise ValueError('MODEL_IDENTITY_MISMATCH')
    from PIL import Image
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    spec = importlib.util.spec_from_file_location('vision_sidecar', ROOT / 'tools/model-runtimes/vision/vision_sidecar.py')
    sidecar = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sidecar)
    engine = sidecar.Engines(str(model_dir), '', 'cpu', 0)
    modes = ('generic', 'query') if stage == 'development' else ('query',)
    observations = {mode: [] for mode in modes}
    for sample in manifest['samples']:
        with Image.open(pack / sample['file']) as original:
            image = original.convert('RGB')
        width, height = image.size
        for mode in modes:
            start = time.monotonic()
            if mode == 'generic':
                result = engine.analyze(image, ['detect'], 256)['detect']
                boxes, labels = result['bboxes'], result['labels']
            else:
                boxes, labels = predict_query(engine, image, sample['targetLabel'])
            elapsed = time.monotonic() - start
            if len(boxes) != len(labels):
                raise ValueError('INCONSISTENT_MODEL_OUTPUT')
            predictions = [[float(b[0]) / width, float(b[1]) / height, float(b[2]) / width, float(b[3]) / height]
                           for b, label in zip(boxes, labels)
                           if mode == 'query' or label.strip().casefold() == sample['targetLabel'].casefold()]
            counts = evaluation.score(sample['boxes'], predictions, manifest['evaluation']['iouThreshold'])
            observations[mode].append({'imageId': sample['imageId'], 'targetLabel': sample['targetLabel'],
                                       'predictions': predictions, 'seconds': round(elapsed, 3), **counts})
    measurements = {mode: {'samples': samples, **summarize(samples, manifest['evaluation'])}
                    for mode, samples in observations.items()}
    selected = 'query'
    if stage == 'development':
        query, generic = measurements['query'], measurements['generic']
        if not query['thresholdsMet'] or query['microRecall'] <= (generic['microRecall'] or 0):
            selected = None
    return {'schemaVersion': 'ghatana.media.open-images-vision-grounding-result.v1', 'stage': stage,
            'manifestSha256': evaluation.digest(pack / 'manifest.json'), 'licenseEvidenceSha256': PINS[stage][1],
            'runnerSha256': evaluation.digest(Path(__file__)), 'developmentResultSha256': prior_sha,
            'sidecarSha256': evaluation.SIDECAR_SHA, 'modelManifestSha256': evaluation.MODEL_MANIFEST_SHA,
            'model': model, 'runtimeVersions': versions, 'device': 'CPU', 'computeDtype': 'float32',
            'maxNewTokens': 256, 'numBeams': 3, 'selectedMode': selected, 'measurements': measurements,
            'peakRssKiB': resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            'qualification': 'DEVELOPMENT_ONLY_NOT_PRODUCTION_QUALIFICATION'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model-dir', type=Path, required=True)
    parser.add_argument('--stage', choices=('development', 'heldout'), required=True)
    args = parser.parse_args()
    destination = (DEVELOPMENT if args.stage == 'development' else HELD_OUT) / 'result-cpu.json'
    if destination.exists():
        raise SystemExit('RESULT_ALREADY_EXISTS')
    result = evaluate(args.model_dir, args.stage)
    with destination.open('x') as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write('\n')
    print(json.dumps({mode: {key: value for key, value in measurement.items() if key != 'samples'}
                      for mode, measurement in result['measurements'].items()}))
