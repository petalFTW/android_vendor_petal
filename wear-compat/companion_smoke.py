#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Drive the local companion fixtures through the real Android activity result path."""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

CLIENT = 'org.petalos.wearfixture.companion.client'
PEER = 'org.petalos.wearfixture.companion.peer'
CLASSES = 'org.petalos.wearfixture.'
REVIEW = f'{PEER}/{CLASSES}CompanionPhoneActivity'


def run(serial):
    adb = ['adb', '-s', serial]
    out = Path(__file__).resolve().parent / 'out'

    def call(*args):
        return subprocess.check_output([*adb, *args], text=True, timeout=20)

    def node(package, label):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            xml = call('exec-out', 'uiautomator', 'dump', '/dev/tty')
            start, end = xml.find('<hierarchy'), xml.rfind('</hierarchy>')
            if start >= 0 and end > start:
                tree = ET.fromstring(xml[start:end + len('</hierarchy>')])
                for view in tree.iter('node'):
                    if view.get('package') == package and view.get('text', '').casefold() == label.casefold():
                        return view
        raise RuntimeError(f'{label!r} did not appear in {package}. Check that the test device is unlocked.')

    def tap(package, text):
        view = node(package, text)
        if view.get('enabled') != 'true' or view.get('clickable') != 'true':
            raise RuntimeError(f'{text!r} is not clickable')
        left, top, right, bottom = map(int, re.findall(r'\d+', view.get('bounds', '')))
        call('shell', 'input', 'tap', str((left + right) // 2), str((top + bottom) // 2))

    print(call('shell', 'getprop', 'ro.build.fingerprint').strip(), flush=True)
    for name in ('companion-peer', 'companion-client'):
        print(call('install', '-r', str(out / f'{name}.apk')).strip(), flush=True)
    call('shell', 'am', 'force-stop', CLIENT)
    call('shell', 'am', 'start', '-W', '-n', f'{CLIENT}/{CLASSES}CompanionClientActivity')
    if 'feature:android.hardware.type.watch' in call('shell', 'pm', 'list', 'features').splitlines():
        tap(CLIENT, 'Send test handoff')
        node(CLIENT, 'Local handoff is only available on the phone.')
        print('Local handoff was not attempted on Wear OS.', flush=True)
        return

    reply = subprocess.run([*adb, 'shell', 'am', 'start', '-W', '-n', REVIEW],
                           capture_output=True, text=True, timeout=20)
    if 'Permission Denial' not in reply.stdout + reply.stderr:
        raise RuntimeError('Android did not reject the unprivileged direct launch of the review activity.')
    print('Unprivileged review launch rejected.', flush=True)

    for choice, expected in (
            ('Accept test request', 'Phone returned: accepted.'),
            ('Decline test request', 'Phone returned: declined.'),
            (None, 'Phone returned: canceled.')):
        tap(CLIENT, 'Send test handoff')
        node(PEER, 'Phone-side test activity')
        if choice:
            tap(PEER, choice)
        else:
            call('shell', 'input', 'keyevent', 'KEYCODE_BACK')
        node(CLIENT, expected)
        print(expected, flush=True)

    call('shell', 'pm', 'disable-user', '--user', '0', PEER)
    try:
        tap(CLIENT, 'Send test handoff')
        node(CLIENT, 'Companion unavailable. Check that the simulator service is enabled.')
    finally:
        call('shell', 'pm', 'default-state', '--user', '0', PEER)
    print('Unavailable companion was reported.', flush=True)


if __name__ == '__main__':
    if len(sys.argv) != 2:
        raise SystemExit('Usage: python3 companion_smoke.py ADB_SERIAL')
    run(sys.argv[1])
