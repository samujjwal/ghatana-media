#!/usr/bin/env python3
"""Prepare eight pinned, non-person validation examples without running a model.

Requires locally cached official metadata. At most 24 publisher pages and eight
distributed images are fetched. No pilot image or pilot target class is reused.
"""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import re

import open_images_license as license_tools

ROOT = Path(__file__).resolve().parents[2]
PILOT = ROOT / 'examples/media-reference-pack/open-images-vision-pilot-v1'
CLASSES = ('car', 'coffee cup', 'umbrella', 'book', 'aircraft', 'bus', 'laptop', 'motorcycle')
FOLLOWUP_CLASSES = {
    'development': ('table', 'dog', 'flower', 'candle'),
    'heldout': ('lamp', 'fork', 'spoon', 'knife', 'vase', 'guitar', 'train', 'piano'),
}
PACK_ROOT = ROOT / 'examples/media-reference-pack'
SEED = 'ghatana-florence-heldout-v1:'
PAGE_LIMIT = 1024 * 1024
IMAGE_LIMIT = 2 * 1024 * 1024


def rows(path, digest):
    if license_tools.sha(path.read_bytes()) != digest:
        raise ValueError('CACHED_METADATA_DIGEST_MISMATCH')
    with path.open(encoding='utf-8-sig', newline='') as stream:
        return list(csv.DictReader(stream))


def prepare(metadata_dir, human_path, output, followup=None):
    classes = FOLLOWUP_CLASSES[followup] if followup else CLASSES
    seed = 'ghatana-florence-followup-' + followup + '-v1:' if followup else SEED
    pilot = json.loads((PILOT / 'manifest.json').read_text())
    source = pilot['annotationSource']
    metadata = rows(metadata_dir / 'validation-images-with-rotation.csv', source['imageMetadataSha256'])
    boxes = rows(metadata_dir / 'validation-annotations-bbox.csv', source['boxesSha256'])
    # The class description file is a two-column CSV without a header.
    class_path = metadata_dir / 'oidv7-class-descriptions-boxable.csv'
    if license_tools.sha(class_path.read_bytes()) != source['classNamesSha256']:
        raise ValueError('CACHED_METADATA_DIGEST_MISMATCH')
    with class_path.open(encoding='utf-8-sig', newline='') as stream:
        names = dict(csv.reader(stream))
    human = rows(human_path, license_tools.HUMAN_SHA)
    human_ids = {mid for mid, name in names.items() if name.casefold() in license_tools.HUMAN_CLASSES}
    if license_tools.PERSON not in human_ids:
        raise ValueError('PERSON_CLASS_UNAVAILABLE')
    by_image = {}
    for row in human:
        by_image.setdefault(row['ImageID'], []).append(row)
    meta = {r['ImageID']: r for r in metadata}
    excluded = {s['imageId'] for s in pilot['samples']}
    if followup:
        prior = [PACK_ROOT / 'open-images-vision-heldout-v1']
        if followup == 'heldout':
            prior.append(PACK_ROOT / 'open-images-vision-development-v1')
        for pack in prior:
            excluded.update(s['imageId'] for s in json.loads((pack / 'manifest.json').read_text())['samples'])
    targets = {mid: name for mid, name in names.items() if name.casefold() in classes}
    candidates = {name: set() for name in classes}
    for row in boxes:
        image_id, label = row['ImageID'], row['LabelName']
        item = meta.get(image_id, {})
        if (label not in targets or image_id in excluded or item.get('Subset') != 'validation'
                or item.get('License') != license_tools.LICENSE
                or not re.fullmatch(r'https://www\.flickr\.com/photos/[^/]+/[0-9]+', item.get('OriginalLandingURL', ''))
                or not item.get('Author') or not item.get('OriginalURL')
                or not license_tools.nonperson(by_image.get(image_id, []), human_ids)):
            continue
        candidates[targets[label].casefold()].add((image_id, label))
    samples, evidence = [], []
    output.mkdir(parents=True, exist_ok=True)
    if any(output.iterdir()):
        raise ValueError('OUTPUT_NOT_EMPTY')
    page_budget = 64 if followup else 20  # four pages already inspected for the original set
    for name in classes:
        ranked = sorted(candidates[name], key=lambda item: hashlib.sha256((seed + item[0]).encode()).digest())
        if not followup and name == 'car':
            ranked = ranked[2:]  # two previously rejected publisher pages
        for image_id, label in ranked:
            if image_id in excluded:
                continue
            if page_budget <= 0:
                raise ValueError('PUBLISHER_PAGE_BUDGET_EXHAUSTED')
            page_budget -= 1
            item = meta[image_id]
            page, author = item['OriginalLandingURL'], item['Author']
            try:
                publisher = license_tools.publisher_photo(license_tools.fetch(page, PAGE_LIMIT, 'www.flickr.com'), page, author)
            except (ValueError, OSError):
                continue
            url = f'https://open-images-dataset.s3.amazonaws.com/validation/{image_id}.jpg'
            image = license_tools.fetch(url, IMAGE_LIMIT, 'open-images-dataset.s3.amazonaws.com')
            annotations = [license_tools.normalized_box(r) for r in boxes if r['ImageID'] == image_id and r['LabelName'] == label]
            (output / (image_id + '.jpg')).write_bytes(image)
            samples.append({'imageId': image_id, 'file': image_id + '.jpg', 'sha256': license_tools.sha(image),
                            'sizeBytes': len(image), 'targetLabel': name, 'labelId': label, 'boxes': annotations,
                            'source': {'originalPage': page, 'author': author, 'originalImageUrl': item['OriginalURL'],
                                       'imageUrl': url, 'license': 'CC-BY-2.0', 'licenseUrl': license_tools.LICENSE}})
            evidence.append({'imageId': image_id, 'sha256': license_tools.sha(image), 'distributedUrl': url,
                             'originalPage': page, 'originalUrl': item['OriginalURL'],
                             'originalMd5Base64': item['OriginalMD5'], 'author': author, 'title': item['Title'],
                             'license': 'CC-BY-2.0', 'publisherEvidence': publisher,
                             'personVerification': 'verification:0', 'targetLabelId': label,
                             'boxesSha256': license_tools.sha(license_tools.canonical(annotations))})
            excluded.add(image_id)
            break
        else:
            raise ValueError('INSUFFICIENT_VERIFIED_CANDIDATES: ' + name)
    manifest = {'schemaVersion': 'ghatana.media.open-images-vision-pilot.v1',
                'purpose': ('Frozen ' + followup + ' evaluation, disjoint from prior image sets' if followup else
                            'Held-out development evaluation; eight independently annotated non-person validation images, distinct from pilot'),
                'selection': {'seed': seed, 'classes': classes, 'maxPublisherPages': 64 if followup else 24,
                              'maxImages': len(classes),
                              'maxPageBytes': PAGE_LIMIT, 'maxImageBytes': IMAGE_LIMIT},
                'annotationSource': source, 'model': pilot['model'], 'evaluation': pilot['evaluation'], 'samples': samples}
    (output / 'manifest.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n')
    admission = {'schemaVersion': 'ghatana.media.open-images-license-admission.v1',
                 'manifestSha256': license_tools.sha((output / 'manifest.json').read_bytes()),
                 'annotationSource': {**source, 'humanLabelsUrl': license_tools.HUMAN_URL,
                                      'humanLabelsSha256': license_tools.HUMAN_SHA},
                 'records': evidence, 'excluded': [], 'scope': 'LOCAL_VISION_EVALUATION_ONLY',
                 'qualification': 'NOT_QUALIFIED'}
    (output / 'license-admission.json').write_text(json.dumps(admission, indent=2, ensure_ascii=False) + '\n')
    license_tools.verify_local(output)
    return manifest


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--metadata-dir', required=True, type=Path)
    parser.add_argument('--human-labels', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--followup', choices=tuple(FOLLOWUP_CLASSES),
                        help='Prepare a disjoint development set or a fresh held-out set before inference')
    args = parser.parse_args()
    prepare(args.metadata_dir, args.human_labels, args.output, args.followup)
