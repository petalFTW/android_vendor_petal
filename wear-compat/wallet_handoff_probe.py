#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Report the foreground Wear Wallet stage without saving account or pass data.

Open Wallet or tap Add a card manually, then run this with the emulator serial.
The probe does not launch activities, change device state, or inspect logs.
"""
import argparse
import json
import re
import subprocess
import xml.etree.ElementTree as ET

WALLET = 'com.google.android.apps.walletnfcrel'
COMPAT_JAR = '/system/framework/petal-wear-compat.jar'


def probe(serial):
    def adb(*args):
        return subprocess.run(
            ['adb', '-s', serial, *args], capture_output=True, text=True,
            timeout=20, check=True,
        ).stdout

    package = adb('shell', 'dumpsys', 'package', WALLET)
    version = re.search(r'^\s*versionName=(\S+)', package, re.M)
    libraries = re.search(r'^ +usesLibraryFiles:\s*\n((?:^ +/[^\n]+\n)+)', package, re.M)
    features = set(adb('shell', 'pm', 'list', 'features').splitlines())
    activities = adb('shell', 'dumpsys', 'activity', 'activities')
    resumed = re.search(r'topResumedActivity=ActivityRecord\{\S+ u\d+ (\S+)', activities)
    component = resumed[1] if resumed else ''

    stage = 'wallet_not_foreground'
    if component.startswith(WALLET + '/'):
        activity = component.rsplit('.', 1)[-1]
        stage = {
            'NoAccountsOnDeviceActivity': 'account_setup_required',
            'WalletThemedWearCardListActivity': 'card_list_activity',
            'TokenizationStatusActivity': 'card_setup_status',
        }.get(activity, 'other_wallet_activity')

    # Read only the status screen, and match a fixed English label. Never emit
    # raw UI, account dumps, logcat, or arbitrary view content.
    if stage == 'card_setup_status':
        raw = adb('exec-out', 'uiautomator', 'dump', '/dev/tty')
        match = re.search(r'<hierarchy\b.*?</hierarchy>', raw, re.S)
        if match:
            try:
                tree = ET.fromstring(match[0])
            except ET.ParseError:
                tree = None
            if tree is not None and any(
                node.get('package') == WALLET
                and node.get('text', '').strip().casefold() == 'please check your connection to the phone'
                for node in tree.iter('node')
            ):
                stage = 'phone_connection_error'

    return {
        'wallet_version': version[1] if version else None,
        'wallet_uses_petal_wear_compat': bool(libraries and COMPAT_JAR in libraries[1].split()),
        'watch_feature': 'feature:android.hardware.type.watch' in features,
        'nfc_feature': 'feature:android.hardware.nfc' in features,
        'stage': stage,
    }


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial', help='ADB serial for the emulator running Wear Wallet')
    args = parser.parse_args()
    try:
        print(json.dumps(probe(args.serial), indent=2))
    except (OSError, subprocess.SubprocessError) as exc:
        parser.exit(1, f'Wallet probe could not read the device ({type(exc).__name__}).\n')
