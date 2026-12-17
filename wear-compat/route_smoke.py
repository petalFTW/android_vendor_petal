#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Launch through Wear Compat and verify real request/reply on disposable emulators."""
import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

LAUNCHER = 'org.petalos.wearcompat.launcher'
CLIENT = 'org.petalos.wearfixture.route.client'
PEER = 'org.petalos.wearfixture.route.peer'
AUTHORITY = 'org.petalos.wearfixture.route.endpoint'
INCREMENT = 'Increment phone counter'


def run(serial):
    adb = ['adb', '-s', serial]
    out = Path(__file__).resolve().parent / 'out'

    def call(*args):
        return subprocess.check_output([*adb, *args], text=True, timeout=30)

    def find(package, text):
        until = time.monotonic() + 30
        while time.monotonic() < until:
            xml = call('exec-out', 'uiautomator', 'dump', '/dev/tty')
            match = re.search(r'<hierarchy\b.*?</hierarchy>', xml, re.S)
            if match:
                for node in ET.fromstring(match[0]).iter('node'):
                    if node.get('package') == package and node.get('text', '').casefold() == text.casefold():
                        return node
        raise RuntimeError(f'{package} did not show {text!r}')

    def tap(package, text):
        node = find(package, text)
        left, top, right, bottom = map(int, re.findall(r'\d+', node.get('bounds', '')))
        call('shell', 'input', 'tap', str((left + right) // 2), str((top + bottom) // 2))

    for name in ('route-peer', 'route-client', 'wear-launcher'):
        print(call('install', '-r', str(out / f'{name}.apk')).strip(), flush=True)
    for package in (LAUNCHER, CLIENT, PEER):
        call('shell', 'am', 'force-stop', package)
    denial = subprocess.run([*adb, 'shell', 'content', 'call', '--uri', f'content://{AUTHORITY}',
                             '--method', 'org.petalos.wearcompat.discover.v1', '--arg', 'phone_counter'],
                            capture_output=True, text=True, timeout=20)
    if not re.search(r'Permission Denial|Unauthorized Wear client', denial.stdout + denial.stderr):
        raise RuntimeError(f'Unprivileged discovery was not rejected: {denial.stdout} {denial.stderr}')
    print('Unprivileged discovery rejected', flush=True)
    call('shell', 'am', 'start', '-W', '-n', f'{LAUNCHER}/org.petalos.wearfixture.WearLauncherActivity')
    tap(LAUNCHER, 'Wear Route Demo')

    watch = 'feature:android.hardware.type.watch' in call('shell', 'pm', 'list', 'features').splitlines()
    if watch:
        tap(CLIENT, INCREMENT)
        find(CLIENT, 'No companion node')
        print('Wear OS did not use the same-phone node', flush=True)
        return

    for count in (1, 2):
        tap(CLIENT, INCREMENT)
        find(CLIENT, f'Local phone count: {count}')
        print(f'Local phone replied with counter {count}', flush=True)

    call('shell', 'pm', 'disable-user', '--user', '0', PEER)
    try:
        tap(CLIENT, INCREMENT)
        find(CLIENT, 'No companion node')
    finally:
        call('shell', 'pm', 'default-state', '--user', '0', PEER)
    print('Missing companion reported without sending a request', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    run(parser.parse_args().serial)
