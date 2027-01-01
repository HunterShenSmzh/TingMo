"""Run with python -m unittest discover -s tools/ambience -p test_pack_reactions.py."""
import hashlib
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

import pack_reactions as pack


class OneBundleTest(unittest.TestCase):
    def setUp(self):
        room = tempfile.TemporaryDirectory()
        self.addCleanup(room.cleanup)
        self.root = Path(room.name)
        self.output = self.root / 'release'
        self.base = self.root / 'base.zip'
        old = b'original'
        pin = hashlib.sha256(old).hexdigest()
        component = io.BytesIO()
        with ZipFile(component, 'w') as fx:
            fx.writestr('effects.tsv', f'qf_f084\t{pin}\tshot\t叹息\t叹了一口气\n')
            fx.writestr('qf_f084.mp3', old)
            fx.writestr('CREDITS.md', 'Test')
        with ZipFile(self.base, 'w') as z:
            z.writestr('TingMo-effects-v6.zip', component.getvalue())
            z.writestr('TingMo-ambience-v3.zip', b'ambience')
            z.writestr('TingMo-music-v5.zip', b'music')
            z.writestr('AUDIO-LICENSE.md', b'license')
        self.key = 'qv_084_ma_1'
        self.ids = self.root / 'accepted.txt'
        self.ids.write_text(self.key, encoding='utf-8')
        self.take = self.root / (self.key + '.mp3')
        self.take.write_bytes(b'reviewed')
        self.take.with_suffix('.json').write_text(
            json.dumps(dict(sha=pack.digest(self.take), ms=850)), encoding='utf-8')

    def build(self, dest):
        with patch.object(pack, 'EXPECTED', pack.digest(self.base)), redirect_stdout(io.StringIO()):
            pack.bundle(self.base, self.root, self.ids, dest)

    def test_one_reproducible_bundle_with_old_and_new_recordings(self):
        self.build(self.output)
        result = self.output / 'TingMo-Immersive-v3.zip'
        self.assertEqual([result], list(self.output.iterdir()))
        with ZipFile(result) as bundle:
            self.assertEqual(['TingMo-ambience-v3.zip', 'TingMo-music-v5.zip',
                              'TingMo-effects-v7.zip', 'AUDIO-LICENSE.md'], bundle.namelist())
            self.assertEqual(b'ambience', bundle.read('TingMo-ambience-v3.zip'))
            self.assertEqual(b'music', bundle.read('TingMo-music-v5.zip'))
            self.assertEqual(b'license', bundle.read('AUDIO-LICENSE.md'))
            with bundle.open('TingMo-effects-v7.zip') as stream, ZipFile(stream) as fx:
                self.assertEqual('effects.tsv', fx.namelist()[0])
                self.assertEqual(b'original', fx.read('qf_f084.mp3'))
                self.assertEqual(b'reviewed', fx.read(self.take.name))
                self.assertIn(self.key, fx.read('effects.tsv').decode())
        self.build(self.root / 'another')
        self.assertEqual(pack.digest(result), pack.digest(self.root / 'another' / result.name))

    def test_replaced_recording_fails_before_publishing(self):
        self.take.write_bytes(b'different')
        with self.assertRaisesRegex(ValueError, 'changed take'):
            self.build(self.output)
        self.assertEqual([], list(self.output.iterdir()))
