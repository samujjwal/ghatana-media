#!/usr/bin/env python3
"""Evaluate a score filter for Florence query boxes without treating scores as calibrated confidence."""
import argparse
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import resource
import time

SPEC = importlib.util.spec_from_file_location(
    'grounding', Path(__file__).with_name('evaluate-open-images-vision-grounding.py'))
grounding = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(grounding)


def box_scores(tokens, log_probabilities, expected):
    """Match generated location token groups to the processor's ordered boxes."""
    if len(tokens) != len(log_probabilities):
        raise ValueError('TOKEN_SCORE_LENGTH_MISMATCH')
    groups, current = [], []
    for token, probability in zip(tokens, log_probabilities):
        if re.fullmatch(r'<loc_\d+>', token):
            if not math.isfinite(probability) or probability > 0:
                raise ValueError('INVALID_TOKEN_SCORE')
            current.append(probability)
            if len(current) == 4:
                groups.append(sum(current) / 4)
                current = []
        elif current:
            raise ValueError('INCOMPLETE_LOCATION_TOKENS')
    if current or len(groups) != expected:
        raise ValueError('LOCATION_SCORE_BINDING_MISMATCH')
    return groups


def predict(engine, image, target):
    import torch
    model, processor, dtype = engine.load_florence()
    inputs = processor(text=grounding.QUERY + target, images=image, return_tensors='pt')
    inputs = {k: v.to(engine.device, dtype) if v.is_floating_point() else v.to(engine.device) for k, v in inputs.items()}
    with torch.inference_mode():
        generated = model.generate(**inputs, max_new_tokens=256, num_beams=3, do_sample=False,
                                   return_dict_in_generate=True, output_scores=True,
                                   stopping_criteria=engine._stopping_criteria(None))
        scores = model.compute_transition_scores(generated.sequences, generated.scores,
                                                 generated.beam_indices, normalize_logits=True)
    text = processor.batch_decode(generated.sequences, skip_special_tokens=False)[0]
    parsed = processor.post_process_generation(text, task=grounding.QUERY, image_size=image.size)[grounding.QUERY]
    if parsed['polygons']:
        raise ValueError('QUERY_RETURNED_POLYGONS')
    boxes = parsed['bboxes']
    count = scores.shape[1]
    token_ids = generated.sequences[0, -count:].tolist()
    tokens = processor.tokenizer.convert_ids_to_tokens(token_ids)
    ranked = box_scores(tokens, scores[0].tolist(), len(boxes))
    width, height = image.size
    return [{'box': [float(b[0]) / width, float(b[1]) / height, float(b[2]) / width, float(b[3]) / height],
             'logScore': score} for b, score in zip(boxes, ranked)]


def measure(manifest, predictions, cutoff):
    samples = []
    for source, predicted in zip(manifest['samples'], predictions):
        boxes = [item['box'] for item in predicted['boxes'] if item['logScore'] >= cutoff]
        counts = grounding.evaluation.score(source['boxes'], boxes, manifest['evaluation']['iouThreshold'])
        samples.append({'imageId': source['imageId'], 'predictions': boxes, **counts})
    return {'samples': samples, **grounding.summarize(samples, manifest['evaluation'])}


def select_cutoff(manifest, predictions, baseline_recall):
    # Pick the highest recall meeting the original floors, then precision, then cutoff.
    candidates = sorted({item['logScore'] for sample in predictions for item in sample['boxes']})
    eligible = []
    for cutoff in candidates:
        metrics = measure(manifest, predictions, cutoff)
        if metrics['thresholdsMet'] and metrics['microRecall'] > baseline_recall:
            eligible.append((metrics['microRecall'], metrics['microPrecision'], cutoff))
    return max(eligible)[2] if eligible else None


def evaluate(model_dir, stage):
    dev, held = grounding.preflight(model_dir)
    manifest, pack = (dev, grounding.DEVELOPMENT) if stage == 'development' else (held, grounding.HELD_OUT)
    cutoff, prior_sha = None, None
    if stage == 'heldout':
        prior = grounding.DEVELOPMENT / 'ranked-result-cpu.json'
        result = json.loads(prior.read_text())
        if (result['runnerSha256'] != grounding.evaluation.digest(Path(__file__))
                or result['manifestSha256'] != grounding.PINS['development'][0] or result['selectedCutoff'] is None):
            raise ValueError('DEVELOPMENT_SELECTION_NOT_CURRENT')
        cutoff, prior_sha = result['selectedCutoff'], grounding.evaluation.digest(prior)
    os.environ['HF_HUB_OFFLINE'] = os.environ['TRANSFORMERS_OFFLINE'] = '1'
    import torch, PIL, safetensors, tokenizers, transformers
    versions = {'torch': torch.__version__, 'transformers': transformers.__version__, 'pillow': PIL.__version__,
                'tokenizers': tokenizers.__version__, 'safetensors': safetensors.__version__}
    if versions != grounding.evaluation.HELD_OUT_RUNTIME:
        raise ValueError('RUNTIME_VERSION_MISMATCH')
    local = json.loads((model_dir / 'ghatana-model-manifest.json').read_text())
    model = manifest['model']
    if (local['modelId'], local['revision'], local['fileSetSha256']) != (model['id'], model['revision'], model['fileSetSha256']):
        raise ValueError('MODEL_IDENTITY_MISMATCH')
    from PIL import Image
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    spec = importlib.util.spec_from_file_location('vision_sidecar', grounding.ROOT / 'tools/model-runtimes/vision/vision_sidecar.py')
    sidecar = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sidecar)
    engine = sidecar.Engines(str(model_dir), '', 'cpu', 0)
    predictions = []
    for sample in manifest['samples']:
        with Image.open(pack / sample['file']) as original:
            image = original.convert('RGB')
        start = time.monotonic()
        boxes = predict(engine, image, sample['targetLabel'])
        predictions.append({'imageId': sample['imageId'], 'boxes': boxes, 'seconds': round(time.monotonic() - start, 3)})
    if stage == 'development':
        baseline = json.loads((grounding.DEVELOPMENT / 'result-cpu.json').read_text())
        if baseline['runnerSha256'] != grounding.evaluation.digest(Path(grounding.__file__)):
            raise ValueError('BASELINE_NOT_CURRENT')
        cutoff = select_cutoff(manifest, predictions, baseline['measurements']['generic']['microRecall'] or 0)
    metrics = measure(manifest, predictions, cutoff) if cutoff is not None else None
    return {'schemaVersion': 'ghatana.media.open-images-vision-ranked-result.v1', 'stage': stage,
            'runnerSha256': grounding.evaluation.digest(Path(__file__)),
            'manifestSha256': grounding.evaluation.digest(pack / 'manifest.json'),
            'licenseEvidenceSha256': grounding.PINS[stage][1], 'developmentResultSha256': prior_sha,
            'modelManifestSha256': grounding.evaluation.MODEL_MANIFEST_SHA,
            'sidecarSha256': grounding.evaluation.SIDECAR_SHA, 'model': model, 'runtimeVersions': versions,
            'scoreMeaning': 'MEAN_LOCATION_TOKEN_LOG_PROBABILITY_UNCALIBRATED',
            'selectedCutoff': cutoff, 'predictions': predictions, 'measurements': metrics,
            'peakRssKiB': resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
            'qualification': 'DEVELOPMENT_ONLY_NOT_PRODUCTION_QUALIFICATION'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model-dir', type=Path, required=True)
    parser.add_argument('--stage', choices=('development', 'heldout'), required=True)
    args = parser.parse_args()
    destination = (grounding.DEVELOPMENT if args.stage == 'development' else grounding.HELD_OUT) / 'ranked-result-cpu.json'
    if destination.exists():
        raise SystemExit('RESULT_ALREADY_EXISTS')
    result = evaluate(args.model_dir, args.stage)
    with destination.open('x') as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write('\n')
    metrics = result['measurements']
    print(json.dumps({'selectedCutoff': result['selectedCutoff'],
                      'measurements': {k: v for k, v in metrics.items() if k != 'samples'} if metrics else None}))
