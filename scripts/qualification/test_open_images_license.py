import json
from pathlib import Path
import shutil
import tempfile
import unittest

import open_images_license as licenses


class OpenImagesLicenseTest(unittest.TestCase):
    def test_requires_explicit_human_verified_person_negative(self):
        negative = {'LabelName': licenses.PERSON, 'Source': 'verification', 'Confidence': '0'}
        positive = {**negative, 'Confidence': '1'}
        human_face = {'LabelName': '/m/face', 'Source': 'verification', 'Confidence': '1'}
        human_ids = {licenses.PERSON, '/m/face'}
        self.assertTrue(licenses.nonperson([negative], human_ids))
        self.assertFalse(licenses.nonperson([], human_ids))
        self.assertFalse(licenses.nonperson([{**negative, 'Source': 'machine'}], human_ids))
        self.assertFalse(licenses.nonperson([positive], human_ids))
        self.assertFalse(licenses.nonperson([negative, positive], human_ids))
        self.assertFalse(licenses.nonperson([negative, human_face], human_ids))

    def test_photo_specific_publisher_license_and_creator_are_required(self):
        page = 'https://www.flickr.com/photos/example/123'
        photo = {'@type': 'ImageObject', 'license': licenses.LICENSE,
                 'creator': {'name': 'Example', 'url': page.rsplit('/', 1)[0]},
                 'contentUrl': 'https://live.staticflickr.com/1/123_abcd.jpg'}

        def html(item, canonical=page):
            graph = json.dumps({'@graph': [item]})
            return (f'<link rel="canonical" href="{canonical}">'
                    f'<script type="application/ld+json">{graph}</script>').encode()

        self.assertEqual(licenses.publisher_photo(html(photo), page, 'Example')['creator'], 'Example')
        for item in ({**photo, 'license': 'https://creativecommons.org/licenses/by-nc/2.0/'},
                     {**photo, 'contentUrl': 'https://live.staticflickr.com/1/124_abcd.jpg'},
                     {**photo, 'creator': {'name': 'Example', 'url': 'https://example.com'}}):
            with self.assertRaises(ValueError):
                licenses.publisher_photo(html(item), page, 'Example')
        with self.assertRaises(ValueError):
            licenses.publisher_photo(html(photo, page + '0'), page, 'Example')

    def test_box_flags_and_coordinates_are_bound(self):
        box = {'xyxy': [0.1, 0.2, 0.3, 0.4], 'group': False, 'occluded': False,
               'truncated': False, 'depiction': False, 'inside': False, 'source': 'verification'}
        self.assertTrue(licenses.same_boxes([box], [box]))
        self.assertFalse(licenses.same_boxes([box], [{**box, 'group': True}]))
        self.assertFalse(licenses.same_boxes([box], [{**box, 'xyxy': [0.1, 0.2, 0.4, 0.4]}]))

    def test_frozen_evidence_binds_exact_local_bytes(self):
        evidence = licenses.verify_local()
        self.assertEqual(len(evidence['records']), 3)
        self.assertEqual([r['imageId'] for r in evidence['excluded']], ['097d056ffa82fced'])
        with tempfile.TemporaryDirectory() as directory:
            pack = Path(directory)
            for name in ('manifest.json', 'license-admission.json'):
                shutil.copyfile(licenses.PACK / name, pack / name)
            for record in evidence['records']:
                name = record['imageId'] + '.jpg'
                shutil.copyfile(licenses.PACK / name, pack / name)
            licenses.verify_local(pack)
            image = pack / (evidence['records'][0]['imageId'] + '.jpg')
            image.write_bytes(image.read_bytes() + b'tampered')
            with self.assertRaisesRegex(ValueError, 'ADMISSION_BINDING_MISMATCH'):
                licenses.verify_local(pack)


if __name__ == '__main__':
    unittest.main()
