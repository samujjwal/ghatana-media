"""Bounded Open Images source verification for the existing local vision pilot.

Refresh reads pinned official metadata and individual public publisher pages. Normal
catalog generation is offline and checks the frozen evidence against the local bytes.
"""
import argparse
import csv
import hashlib
import io
import json
from pathlib import Path
import re
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / 'examples/media-reference-pack/open-images-vision-pilot-v1'
HUMAN_URL = 'https://storage.googleapis.com/openimages/v5/validation-annotations-human-imagelabels-boxable.csv'
HUMAN_SHA = 'd5ff236d3cdbba36dac1ee6f7fdf9a26934205cbec5b933b0872722e2b6d3417'
PERSON = '/m/01g317'
LICENSE = 'https://creativecommons.org/licenses/by/2.0/'
HUMAN_CLASSES = {'person', 'man', 'woman', 'boy', 'girl', 'human face', 'human body', 'human head'}
MAX_METADATA = 32 * 1024 * 1024
MAX_PAGE = 2 * 1024 * 1024
MAX_IMAGE = 2 * 1024 * 1024


def sha(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()


def fetch(url, limit, expected_host):
    if urlsplit(url).scheme != 'https' or urlsplit(url).hostname != expected_host:
        raise ValueError('UNTRUSTED_SOURCE_URL')
    with urlopen(Request(url, headers={'User-Agent': 'Mozilla/5.0'}), timeout=60) as response:
        if urlsplit(response.url).hostname != expected_host:
            raise ValueError('UNTRUSTED_REDIRECT')
        length = response.headers.get('Content-Length')
        if length and int(length) > limit:
            raise ValueError('SOURCE_TOO_LARGE')
        data = response.read(limit + 1)
    if len(data) > limit:
        raise ValueError('SOURCE_TOO_LARGE')
    return data


def official_bytes(url, pin):
    data = fetch(url, MAX_METADATA, 'storage.googleapis.com')
    if sha(data) != pin:
        raise ValueError('UPSTREAM_METADATA_DIGEST_MISMATCH')
    return data.decode('utf-8-sig')


def official_csv(url, pin):
    return list(csv.DictReader(io.StringIO(official_bytes(url, pin))))


def publisher_photo(html, page, author):
    """Require a photo-specific publisher JSON-LD license and creator, and its canonical page."""
    text = html.decode('utf-8')
    photo = re.fullmatch(r'https://www\.flickr\.com/photos/[^/]+/([0-9]+)', page)
    canonical_link = re.search(r'<link\b[^>]*\brel="canonical"[^>]*\bhref="([^"]+)"', text, re.I)
    if not photo or not canonical_link or canonical_link.group(1) != page:
        raise ValueError('PUBLISHER_PAGE_MISMATCH')
    objects = []
    for raw in re.findall(r'<script[^>]*type="application/ld\+json"[^>]*>(.*?)</script>', text, re.S | re.I):
        doc = json.loads(raw)
        objects.extend(item for item in doc.get('@graph', []) if item.get('@type') == 'ImageObject')
    if not objects:
        raise ValueError('PUBLISHER_LICENSE_UNAVAILABLE')
    evidence = set()
    for item in objects:
        creator = item.get('creator') or item.get('author') or {}
        image_url = item.get('contentUrl', '')
        if (item.get('license') != LICENSE or creator.get('name') != author
                or creator.get('url') != page.rsplit('/', 1)[0]
                or urlsplit(image_url).scheme != 'https'
                or urlsplit(image_url).hostname not in {'live.staticflickr.com', 'farm5.staticflickr.com'}
                or not re.search(r'/' + photo.group(1) + r'_', urlsplit(image_url).path)):
            raise ValueError('PUBLISHER_LICENSE_OR_CREATOR_MISMATCH')
        evidence.add((item['license'], creator['name'], creator.get('url', '')))
    if len(evidence) != 1:
        raise ValueError('AMBIGUOUS_PUBLISHER_METADATA')
    license_url, name, creator_url = evidence.pop()
    return {'licenseUrl': license_url, 'creator': name, 'creatorUrl': creator_url, 'canonicalPage': page,
            'pageSha256': sha(html)}


def nonperson(labels, human_ids):
    person = [r for r in labels if r['LabelName'] == PERSON and r['Source'] == 'verification']
    if len(person) != 1 or person[0]['Confidence'] != '0':
        return False
    return not any(r['LabelName'] in human_ids and r['Confidence'] != '0'
                   for r in labels if r['Source'] in {'verification', 'crowdsource-verification'})


def normalized_box(row):
    return {'xyxy': [float(row[k]) for k in ('XMin', 'YMin', 'XMax', 'YMax')],
            'group': row['IsGroupOf'] == '1', 'occluded': row['IsOccluded'] == '1',
            'truncated': row['IsTruncated'] == '1', 'depiction': row['IsDepiction'] == '1',
            'inside': row['IsInside'] == '1', 'source': row['Source']}


def same_boxes(actual, expected):
    def key(b):
        return tuple(round(v, 7) for v in b['xyxy']) + tuple(b[k] for k in
            ('group', 'occluded', 'truncated', 'depiction', 'inside', 'source'))
    return sorted(map(key, actual)) == sorted(map(key, expected))


def refresh(pack=PACK):
    manifest = json.loads((pack / 'manifest.json').read_text())
    source = manifest['annotationSource']
    metadata = official_csv(source['imageMetadataUrl'], source['imageMetadataSha256'])
    boxes = official_csv(source['boxesUrl'], source['boxesSha256'])
    class_names = dict(csv.reader(io.StringIO(official_bytes(source['classNamesUrl'], source['classNamesSha256']))))
    human = official_csv(HUMAN_URL, HUMAN_SHA)
    human_ids = {mid for mid, name in class_names.items() if name.casefold() in HUMAN_CLASSES}
    if PERSON not in human_ids:
        raise ValueError('PERSON_CLASS_UNAVAILABLE')
    meta = {r['ImageID']: r for r in metadata}
    records, excluded = [], []
    for sample in manifest['samples']:
        image_id = sample['imageId']
        labels = [r for r in human if r['ImageID'] == image_id]
        if not nonperson(labels, human_ids):
            excluded.append({'imageId': image_id, 'reason': 'NO_EXPLICIT_VERIFIED_PERSON_NEGATIVE'})
            continue
        row = meta.get(image_id, {})
        src = sample['source']
        if (row.get('Subset') != 'validation' or row.get('License') != LICENSE
                or row.get('OriginalLandingURL') != src['originalPage'] or row.get('Author') != src['author']
                or row.get('OriginalURL') != src.get('originalImageUrl')
                or src.get('license') != 'CC-BY-2.0' or src.get('licenseUrl') != LICENSE):
            raise ValueError('IMAGE_LICENSE_METADATA_MISMATCH')
        expected_url = f'https://open-images-dataset.s3.amazonaws.com/validation/{image_id}.jpg'
        if src.get('imageUrl') != expected_url or sample['file'] != image_id + '.jpg':
            raise ValueError('IMAGE_SOURCE_MISMATCH')
        image = (pack / sample['file']).read_bytes()
        if len(image) > MAX_IMAGE or sha(image) != sample['sha256'] or len(image) != sample['sizeBytes']:
            raise ValueError('LOCAL_IMAGE_DIGEST_MISMATCH')
        if sha(fetch(expected_url, MAX_IMAGE, 'open-images-dataset.s3.amazonaws.com')) != sha(image):
            raise ValueError('DISTRIBUTED_IMAGE_DIGEST_MISMATCH')
        actual = [normalized_box(r) for r in boxes if r['ImageID'] == image_id and r['LabelName'] == sample['labelId']]
        if class_names.get(sample['labelId'], '').casefold() != sample['targetLabel'].casefold() or not actual or not same_boxes(actual, sample['boxes']):
            raise ValueError('ANNOTATION_MISMATCH')
        page = publisher_photo(fetch(src['originalPage'], MAX_PAGE, 'www.flickr.com'), src['originalPage'], src['author'])
        records.append({'imageId': image_id, 'sha256': sha(image), 'distributedUrl': expected_url,
                        'originalPage': row['OriginalLandingURL'], 'originalUrl': row['OriginalURL'],
                        'originalMd5Base64': row['OriginalMD5'], 'author': row['Author'], 'title': row['Title'],
                        'license': 'CC-BY-2.0', 'publisherEvidence': page, 'personVerification': 'verification:0',
                        'targetLabelId': sample['labelId'], 'boxesSha256': sha(canonical(sample['boxes']))})
    return {'schemaVersion': 'ghatana.media.open-images-license-admission.v1',
            'manifestSha256': sha((pack / 'manifest.json').read_bytes()),
            'annotationSource': {**source, 'humanLabelsUrl': HUMAN_URL, 'humanLabelsSha256': HUMAN_SHA},
            'records': records, 'excluded': excluded,
            'scope': 'LOCAL_VISION_EVALUATION_ONLY', 'qualification': 'NOT_QUALIFIED'}


def verify_local(pack=PACK):
    manifest = json.loads((pack / 'manifest.json').read_text())
    evidence = json.loads((pack / 'license-admission.json').read_text())
    if (evidence.get('schemaVersion') != 'ghatana.media.open-images-license-admission.v1'
            or evidence.get('manifestSha256') != sha((pack / 'manifest.json').read_bytes())
            or evidence.get('scope') != 'LOCAL_VISION_EVALUATION_ONLY'
            or evidence.get('qualification') != 'NOT_QUALIFIED'
            or evidence.get('annotationSource') != {**manifest['annotationSource'], 'humanLabelsUrl': HUMAN_URL, 'humanLabelsSha256': HUMAN_SHA}):
        raise ValueError('INVALID_ADMISSION_EVIDENCE')
    samples = {s['imageId']: s for s in manifest['samples']}
    if len(samples) != len(manifest['samples']):
        raise ValueError('DUPLICATE_IMAGE_ID')
    seen = set()
    for record in evidence['records']:
        image_id = record['imageId']
        if not re.fullmatch('[0-9a-f]{16}', image_id) or image_id in seen or image_id not in samples:
            raise ValueError('INVALID_IMAGE_ID')
        seen.add(image_id)
        sample = samples[image_id]
        path = pack / (image_id + '.jpg')
        src = sample['source']
        page = record['publisherEvidence']
        if (sample['file'] != path.name or path.is_symlink() or not path.is_file()
                or path.stat().st_size > MAX_IMAGE or path.stat().st_size != sample['sizeBytes']
                or sha(path.read_bytes()) != record['sha256'] or record['sha256'] != sample['sha256']
                or record['distributedUrl'] != f'https://open-images-dataset.s3.amazonaws.com/validation/{image_id}.jpg'
                or record['originalPage'] != src['originalPage'] or record['author'] != src['author']
                or record['originalUrl'] != src['originalImageUrl'] or src['imageUrl'] != record['distributedUrl']
                or src['license'] != 'CC-BY-2.0' or src['licenseUrl'] != LICENSE
                or record['license'] != 'CC-BY-2.0' or page['licenseUrl'] != LICENSE
                or page['canonicalPage'] != src['originalPage'] or page['creator'] != src['author']
                or page['creatorUrl'] != src['originalPage'].rsplit('/', 1)[0]
                or not re.fullmatch('[a-f0-9]{64}', page['pageSha256'])
                or record['personVerification'] != 'verification:0' or record['targetLabelId'] != sample['labelId']
                or record['boxesSha256'] != sha(canonical(sample['boxes']))):
            raise ValueError('ADMISSION_BINDING_MISMATCH')
    if not 1 <= len(seen) <= 16 or len(samples) > 16:
        raise ValueError('INVALID_SAMPLE_COUNT')
    excluded = [r['imageId'] for r in evidence['excluded']]
    if (len(set(excluded)) != len(excluded) or set(excluded) != set(samples) - seen
            or any(r['reason'] != 'NO_EXPLICIT_VERIFIED_PERSON_NEGATIVE' for r in evidence['excluded'])):
        raise ValueError('INVALID_EXCLUSIONS')
    return evidence


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--refresh-upstream', action='store_true', help='fetch pinned metadata and publisher pages')
    args = parser.parse_args()
    if args.refresh_upstream:
        output = refresh()
        (PACK / 'license-admission.json').write_text(json.dumps(output, indent=2, ensure_ascii=False) + '\n')
    else:
        verify_local()
