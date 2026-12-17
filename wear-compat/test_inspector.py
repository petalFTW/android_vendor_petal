# SPDX-License-Identifier: Apache-2.0
import hashlib
import json
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile

from dex_refs import inspect_dex

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'out'


def run(path, *flags):
    return subprocess.run([sys.executable, str(ROOT / 'inspect_apk.py'), str(path), '--format', 'json', *flags],
                          check=False, capture_output=True, text=True, timeout=120)


def report(path, *flags):
    result = run(path, *flags)
    if result.returncode:
        raise AssertionError(result.stderr)
    return json.loads(result.stdout)


class InspectorTest(unittest.TestCase):
    def test_archive_rejects_traversal_duplicate_and_symlink(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / 'bad.apkm'
            link = zipfile.ZipInfo('link.apk')
            link.create_system = 3
            link.external_attr = (stat.S_IFLNK | 0o777) << 16
            for entries, expected in [(['../outside.apk'], 'unsafe archive path'),
                                      (['base.apk', 'base.apk'], 'duplicate archive path'),
                                      ([link], 'unsafe archive entry type')]:
                with self.subTest(entries=entries):
                    with warnings.catch_warnings(), zipfile.ZipFile(path, 'w') as z:
                        warnings.simplefilter('ignore', UserWarning)
                        for entry in entries:
                            z.writestr(entry, b'ignored')
                    res = run(path)
                    self.assertEqual(res.returncode, 2)
                    self.assertIn(expected, res.stderr)
            self.assertFalse((Path(work).parent / 'outside.apk').exists())

    def test_missing_manifest_and_corrupt_zip(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / 'bad.apk'
            path.write_bytes(b'not an apk')
            self.assertIn('not a zip file', run(path).stderr.lower())
            with zipfile.ZipFile(path, 'w') as z:
                z.writestr('not-a-manifest', b'not an apk')
            self.assertIn('missing or oversized AndroidManifest.xml', run(path).stderr)

    def test_required_library_forecast_and_exact_binary_references(self):
        apk = OUT / 'required.apk'
        before = hashlib.sha256(apk.read_bytes()).hexdigest()
        with tempfile.TemporaryDirectory() as work:
            features = Path(work) / 'features'
            libs = Path(work) / 'libraries'
            features.write_text('feature:reqGlEsVersion=0x30001\n')
            libs.write_text('library:org.apache.http.legacy\n')
            options = ['--libraries-file', str(libs), '--features-file', str(features)]
            stock = report(apk, *options)
            self.assertEqual(stock['forecast']['installation'], 'blocked')
            self.assertIn('required_library_missing', {w['code'] for w in stock['warnings']})
            loaded = report(apk, *options, '--layer')
            self.assertEqual(loaded['forecast']['installation'], 'no known blocker')
            self.assertEqual(loaded['forecast']['launcher_discovery'], 'declared public entry')
            self.assertEqual(loaded['watch']['declarations'][0]['status'], 'unavailable hardware')
            api, = loaded['dex_references']['wear_shared_library']
            self.assertFalse(api['defined_in_apk'])
            self.assertEqual({m['symbol'] for m in api['members']}, {
                'getAvailableButtonKeyCodes(Landroid/content/Context;)[I',
                'getButtonInfo(Landroid/content/Context;I)Landroid/os/Bundle;',
            })
            self.assertTrue(all(m['status'] == 'implemented by the layer' for m in api['members']))
            self.assertEqual(loaded, report(apk, *options, '--layer'))
        self.assertEqual(loaded['apks'][0]['sha256'], before)
        self.assertEqual(hashlib.sha256(apk.read_bytes()).hexdigest(), before)

    def test_reflection_strings_are_not_dex_references(self):
        with zipfile.ZipFile(OUT / 'control.apk') as z:
            dex = z.read('classes.dex')
        self.assertIn(b'com.google.android.wearable.input.WearableInputDevice', dex)
        _, ids = inspect_dex(dex)
        self.assertNotIn('Lcom/google/android/wearable/input/WearableInputDevice;', ids)
        damaged = dex[:-1] + bytes([dex[-1] ^ 1])
        with self.assertRaisesRegex(ValueError, 'checksum mismatch'):
            inspect_dex(damaged)

    def test_apkm_roundtrip_missing_split_and_abi(self):
        base, split = OUT / 'splits/base.apk', OUT / 'splits/config.x86_64.apk'
        self.assertIn('missing_splits', {w['code'] for w in report(base)['warnings']})
        mismatch = report(base.parent)
        self.assertEqual(mismatch['native_abi']['status'], 'incompatible ABI')
        with tempfile.TemporaryDirectory() as work:
            archive = Path(work) / 'bundle.apkm'
            with zipfile.ZipFile(archive, 'w') as z:
                z.write(base, 'base.apk')
                z.write(split, 'split.apk')
                z.writestr('info.json', '{"not trusted":true}')
            r = report(archive, '--abi', 'x86_64')
            self.assertEqual(r['forecast']['installation'], 'no known blocker')
            self.assertEqual(r['native_abi']['matching'], ['x86_64'])
            self.assertEqual(r['apks'][1]['sha256'], hashlib.sha256(split.read_bytes()).hexdigest())
            with tempfile.TemporaryDirectory() as mixed:
                Path(mixed, 'base.apk').write_bytes(base.read_bytes())
                Path(mixed, 'split.apk').write_bytes((OUT / 'watch-only.apk').read_bytes())
                self.assertIn('exactly one base APK', run(mixed).stderr)

    def test_watch_only_no_launch_and_androidx_is_bundled(self):
        watch = report(OUT / 'watch-only.apk')
        self.assertEqual(watch['launcher_entries'], [])
        self.assertTrue(watch['watch']['declarations'][0]['required'])
        androidx = report(OUT / 'androidx.apk')
        widget = next(r for r in androidx['dex_references']['androidx_wear']
                      if r['type'] == 'androidx.wear.widget.BoxInsetLayout')
        self.assertEqual(widget['status'], 'bundled in the APK')
        self.assertEqual(androidx['apks'][0]['libraries'], [])


if __name__ == '__main__':
    unittest.main()
