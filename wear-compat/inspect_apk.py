#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read-only APK compatibility inventory. See README for assumptions and toolchain."""
import argparse
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import stat
import struct
import subprocess
import tempfile
from xml.etree import ElementTree as ET
import zipfile
import zlib

from dex_refs import inspect_dex

A = '{http://schemas.android.com/apk/res/android}'
WEAR = 'com.google.android.wearable'
WEAR_TYPE = WEAR + '.input.WearableInputDevice'
MAPPED = {'getAvailableButtonKeyCodes(Landroid/content/Context;)[I',
          'getButtonInfo(Landroid/content/Context;I)Landroid/os/Bundle;'}
HOSTS = {
    'androidx.wear.tiles.action.BIND_TILE_PROVIDER': 'tile',
    'com.google.android.wearable.action.BIND_TILE_PROVIDER': 'tile',
    'android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST': 'complication',
    'android.service.wallpaper.WallpaperService': 'wallpaper',
    'com.google.android.wearable.watchface.category.WATCH_FACE': 'watch-face',
}
BINDINGS = {
    'com.google.android.wearable.permission.BIND_TILE_PROVIDER': 'tile',
    'com.google.android.wearable.permission.BIND_COMPLICATION_PROVIDER': 'complication',
    'android.permission.BIND_WALLPAPER': 'wallpaper',
}
NFC_SERVICE_ACTIONS = {
    'android.nfc.cardemulation.action.HOST_APDU_SERVICE': 'host card emulation',
    'android.nfc.cardemulation.action.OFF_HOST_APDU_SERVICE': 'off-host card emulation',
    'android.nfc.cardemulation.action.HOST_NFCF_SERVICE': 'host NFC-F card emulation',
}
ABI_ELF = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'armeabi': (1, 40),
           'x86': (1, 3), 'x86_64': (2, 62), 'riscv64': (2, 243)}
MiB = 1024 * 1024


def members(archive, limit):
    files = {}
    paths = set()
    infos = archive.infolist()
    if len(infos) > 65536 or sum(i.file_size for i in infos) > limit:
        raise ValueError('archive exceeds entry count or expanded size limit')
    for i in infos:
        name = i.orig_filename
        path = name.removesuffix('/')
        if (any(p in {'', '.', '..'} for p in path.split('/')) or '\\' in path
                or ':' in path or any(ord(c) < 32 for c in name)):
            raise ValueError(f'unsafe archive path {name!r}')
        kind = stat.S_IFMT(i.external_attr >> 16)
        if kind not in {0, stat.S_IFREG, stat.S_IFDIR} or (kind == stat.S_IFDIR and not i.is_dir()):
            raise ValueError(f'unsafe archive entry type {name!r}')
        if path in paths:
            raise ValueError(f'duplicate archive path {name!r}')
        if i.flag_bits & 1 or i.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
            raise ValueError(f'unsupported encryption or compression for {name!r}')
        paths.add(path)
        if not i.is_dir():
            files[path] = i
    for path in paths:
        while '/' in path:
            path = path.rsplit('/', 1)[0]
            if path in files:
                raise ValueError(f'file used as archive directory: {path!r}')
    return files


def copy_apk(source, dest):
    digest = hashlib.sha256()
    total = 0
    with dest.open('xb') as out:
        while block := source.read(MiB):
            total += len(block)
            if total > 512 * MiB:
                raise ValueError('APK exceeds 512 MiB limit')
            digest.update(block)
            out.write(block)
    return digest.hexdigest(), total


def staged_apks(source, stage):
    def add(reader, name):
        dest = stage / f'{len(result)}.apk'
        digest, size = copy_apk(reader, dest)
        result.append((name, dest, digest))
        return size

    result = []
    if source.is_dir():
        paths = sorted(p for p in source.iterdir() if p.suffix.lower() == '.apk')
    elif source.suffix.lower() == '.apk':
        paths = [source]
    elif source.suffix.lower() == '.apkm':
        if source.is_symlink() or not source.is_file() or source.stat().st_size > 1024 * MiB:
            raise ValueError('APKM is not a regular archive within the 1 GiB limit')
        with zipfile.ZipFile(source) as z:
            files = members(z, 1024 * MiB)
            paths = sorted(p for p in files if p.lower().endswith('.apk'))
            if not 0 < len(paths) <= 256:
                raise ValueError('expected 1–256 APKs in APKM')
            for name in paths:
                with z.open(files[name]) as reader:
                    add(reader, name)
            for name in sorted(files.keys() - set(paths)):
                with z.open(files[name]) as reader:
                    while reader.read(MiB):
                        pass  # Validate even ignored metadata and images; never extract them.
        return result
    else:
        raise ValueError('expected a base .apk, split directory or ZIP-based .apkm')
    if not 0 < len(paths) <= 256:
        raise ValueError('expected 1–256 APKs')
    total = 0
    for path in paths:
        if not path.is_file() or path.is_symlink():
            raise ValueError(f'expected a regular APK: {path.name!r}')
        with path.open('rb') as reader:
            total += add(reader, path.name)
        if total > 1024 * MiB:
            raise ValueError('APK set exceeds 1 GiB limit')
    return result


def tool_output(argv):
    def cap_output():
        resource.setrlimit(resource.RLIMIT_FSIZE, (16 * MiB, 16 * MiB))

    with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
        result = subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=out, stderr=err,
                                timeout=60, preexec_fn=cap_output, check=False,
                                env={**os.environ, 'LC_ALL': 'C.UTF-8'})
        if result.returncode or out.tell() >= 16 * MiB or err.tell() >= 16 * MiB:
            err.seek(0)
            raise ValueError(f'{Path(argv[0]).name} rejected the input or exceeded its output limit: '
                             + err.read(1000).decode('utf-8', 'replace').strip())
        out.seek(0)
        return out.read().decode('utf-8')


def attr(node, name, default=None):
    return node.get(A + name, default) if node is not None else default


def flag(value):
    return {'true': True, 'false': False}.get(value, value)


def attrs(node):
    return {key.removeprefix(A): value for key, value in node.attrib.items()}


def manifest_info(root):
    pkg = root.get('package')
    if root.tag != 'manifest' or not pkg:
        raise ValueError('missing manifest package')
    app = root.find('application')
    sdk = root.find('uses-sdk')
    app_enabled = flag(attr(app, 'enabled', 'true'))
    target = attr(sdk, 'targetSdkVersion', attr(sdk, 'minSdkVersion', '1'))
    components = []
    if app is not None:
        for node in app:
            if node.tag not in {'activity', 'activity-alias', 'service', 'receiver', 'provider'}:
                continue
            filters = [{**attrs(f), 'actions': [attr(a, 'name') for a in f.findall('action')],
                        'categories': [attr(c, 'name') for c in f.findall('category')],
                        'data': [attrs(d) for d in f.findall('data')]} for f in node.findall('intent-filter')]
            permission = attr(node, 'permission', attr(app, 'permission'))
            exported = flag(attr(node, 'exported'))
            if exported is None:
                if node.tag == 'provider':
                    exported = int(target) < 17 if target.isdecimal() else None
                elif not filters:
                    exported = False
                elif target.isdecimal() and int(target) < 31:
                    exported = True
            enabled = flag(attr(node, 'enabled', 'true'))
            enabled = False if app_enabled is False else enabled if app_enabled is True else None
            main = any('android.intent.action.MAIN' in f['actions'] and
                       'android.intent.category.LAUNCHER' in f['categories'] for f in filters)
            hosted = {HOSTS[x] for f in filters for x in f['actions'] + f['categories'] if x in HOSTS}
            if permission in BINDINGS:
                hosted.add(BINDINGS[permission])
            if node.tag != 'service':
                hosted.clear()
            card_emulation = []
            if node.tag == 'service':
                card_emulation = sorted({NFC_SERVICE_ACTIONS[action] for f in filters
                                         for action in f['actions'] if action in NFC_SERVICE_ACTIONS})
            name = attr(node, 'name')
            if name and name.startswith('.'):
                name = pkg + name
            elif name and '.' not in name:
                name = pkg + '.' + name
            components.append(dict(kind=node.tag, name=name, enabled=enabled, exported=exported,
                                   permission=permission, target_activity=attr(node, 'targetActivity'),
                                   intent_filters=filters, surfaces=sorted(hosted), card_emulation=card_emulation,
                                   metadata=[attrs(m) for m in node.findall('meta-data')],
                                   launcher=main and node.tag in {'activity', 'activity-alias'}))
    libraries = []
    if app is not None:
        for tag in ('uses-library', 'uses-native-library', 'uses-static-library', 'uses-sdk-library'):
            for node in app.findall(tag):
                libraries.append(dict(kind=tag, required=flag(attr(node, 'required', 'true')),
                                      name=attr(node, 'name'), attributes=attrs(node)))
    csv = lambda value: sorted({x.strip() for x in (value or '').split(',') if x.strip()})
    return dict(package=pkg, split=root.get('split'), version_name=attr(root, 'versionName'),
                version_code=attr(root, 'versionCode'), version_code_major=attr(root, 'versionCodeMajor'),
                min_sdk=attr(sdk, 'minSdkVersion', '1'), target_sdk=target,
                required_split_types=csv(attr(root, 'requiredSplitTypes')),
                split_types=csv(attr(root, 'splitTypes')), config_for_split=root.get('configForSplit'),
                split_required=flag(attr(root, 'isSplitRequired', 'false')),
                uses_splits=[attr(n, 'name') for n in root.findall('uses-split')],
                libraries=libraries, components=components, features=[
                    dict(name=attr(n, 'name'), required=flag(attr(n, 'required', 'true')), attributes=attrs(n))
                    for n in root.findall('uses-feature')], permissions=[
                    attrs(n) for n in root if n.tag.startswith('uses-permission')],
                standalone=[attrs(n) for n in app.findall('meta-data')
                            if attr(n, 'name') == WEAR + '.standalone'] if app is not None else [])


def read_apk(item, args, remaining):
    name, path, digest = item
    with zipfile.ZipFile(path) as z:
        files = members(z, min(remaining, 1024 * MiB))
        expanded = sum(i.file_size for i in z.infolist())
        if 'AndroidManifest.xml' not in files or files['AndroidManifest.xml'].file_size > 4 * MiB:
            raise ValueError(f'{name!r}: missing or oversized AndroidManifest.xml')
        # Check CRC/local headers before using the Android tools. No entry is extracted to disk.
        if corrupt := z.testzip():
            raise ValueError(f'{name!r}: corrupt archive member {corrupt!r}')
        xml = tool_output([args.apkanalyzer, 'manifest', 'print', str(path)])
        if re.search(r'<!\s*(DOCTYPE|ENTITY)\b', xml, re.I):
            raise ValueError('manifest entity declarations are not accepted')
        manifest = manifest_info(ET.fromstring(xml))
        minimum = manifest['min_sdk']
        sdk_args = []
        if minimum.isdecimal() and int(minimum) <= args.sdk:
            sdk_args = ['--min-sdk-version', str(args.sdk), '--max-sdk-version', str(args.sdk)]
        certs = tool_output([args.apksigner, 'verify', '--print-certs', *sdk_args, str(path)])
        signers = sorted(set(re.findall(r'^Signer #\d+ certificate SHA-256 digest: ([a-fA-F\d]{64})$',
                                        certs, re.M | re.ASCII)))
        if not signers:
            raise ValueError(f'{name!r}: no verified signing certificate fingerprints reported')
        defined, refs, native, gaps = set(), defaultdict(set), defaultdict(list), []
        for entry, info in sorted(files.items()):
            if re.fullmatch(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex', entry):
                if info.file_size > 64 * MiB:
                    raise ValueError(f'{name!r}: {entry} exceeds the 64 MiB DEX limit')
                try:
                    classes, symbols = inspect_dex(z.read(info))
                except ValueError as failure:
                    if str(failure).startswith('unsupported DEX version'):
                        gaps.append(f'{name}:{entry}: {failure}')
                        continue
                    raise
                defined.update(classes)
                for owner, names in symbols.items():
                    refs[owner].update(names)
            elif match := re.fullmatch(r'lib/([^/]+)/([^/]+\.so)', entry):
                abi = match[1]
                with z.open(info) as reader:
                    header = reader.read(20)
                if len(header) < 20 or header[:4] != b'\x7fELF' or header[5] != 1:
                    raise ValueError(f'{name!r}: {entry!r} is not a little-endian ELF library')
                if abi in ABI_ELF and (header[4], int.from_bytes(header[18:20], 'little')) != ABI_ELF[abi]:
                    raise ValueError(f'{name!r}: {entry!r} ELF architecture disagrees with its ABI path')
                native[abi].append(entry)
    return (dict(file=name, sha256=digest, signing_sha256=signers,
                 signing_sdk=args.sdk if sdk_args else None, native=dict(native), **manifest),
            defined, refs, gaps, expanded)


def inventory(source, args, stage):
    apks, warnings, features = [], [], []
    defined, all_refs = set(), defaultdict(set)
    native_per_apk, gaps = [], []

    def warn(stage, code, trigger, resolution):
        warnings.append(dict(stage=stage, code=code, trigger=trigger, resolution=resolution))

    remaining = 2048 * MiB
    for item in staged_apks(source, stage):
        apk, classes, refs, dex_gaps, expanded = read_apk(item, args, remaining)
        remaining -= expanded
        apks.append(apk)
        gaps.extend(dex_gaps)
        defined.update(classes)
        for owner, symbols in refs.items():
            all_refs[owner].update(symbols)
        if len(all_refs) + sum(map(len, all_refs.values())) > 1_000_000:
            raise ValueError('APK set exceeds the symbolic reference inventory limit')
        if apk['native']:
            native_per_apk.append(set(apk['native']))
    bases = [apk for apk in apks if apk['split'] is None]
    if len(bases) != 1:
        raise ValueError('expected exactly one base APK (manifest without a split name)')
    base = bases[0]
    splits = {apk['split'] for apk in apks if apk is not base}
    if len(splits) != len(apks) - 1 or '' in splits:
        raise ValueError('empty or duplicate manifest split names')
    for apk in apks:
        if any(apk[k] != base[k] for k in ('package', 'version_code', 'version_code_major', 'signing_sha256')):
            raise ValueError(f'{apk["file"]!r}: split package, version code or verified signer differs from base')
    apks.sort(key=lambda a: (a is not base, a['split'] or ''))

    blocked, uncertain = False, False
    if not base['min_sdk'].isdecimal():
        uncertain = True
        warn('installation', 'preview_sdk', base['min_sdk'], 'Check the exact preview SDK on the target.')
    elif int(base['min_sdk']) > args.sdk:
        blocked = True
        warn('installation', 'min_sdk', f'APK min SDK {base["min_sdk"]} > target {args.sdk}',
             'Use a supported APK release or a newer Android image.')
    if (args.sdk >= 35 and base['target_sdk'].isdecimal() and int(base['target_sdk']) < 24):
        blocked = True
        warn('installation', 'target_sdk_floor', base['target_sdk'], 'Use an updated app targeting a supported SDK.')
    supplied = {t for apk in apks for t in apk['split_types']}
    missing_types = sorted({t for apk in apks for t in apk['required_split_types']} - supplied)
    needed = {s for apk in apks for s in apk['uses_splits'] + [apk['config_for_split']] if s}
    if missing_types or needed - splits or (base['split_required'] is True and not splits):
        blocked = True
        warn('installation', 'missing_splits', dict(types=missing_types, names=sorted(needed - splits),
                                                   split_required=base['split_required']),
             'Retrieve the full original signed split set for this device; use adb install-multiple.')
    all_abis = sorted(set().union(*native_per_apk))
    common_abis = sorted(set.intersection(*native_per_apk)) if native_per_apk else []
    abi_match = sorted(set(all_abis) & set(args.abi))
    abi_status = 'not-applicable' if not all_abis else 'bundled in the APK' if abi_match else 'incompatible ABI'
    if all_abis and not abi_match:
        blocked = True
        warn('installation', 'no_matching_abi', dict(apk=all_abis, target=args.abi),
             'Use an original release with an ABI supported by the phone userspace.')
    elif abi_match and not set(common_abis) & set(args.abi):
        warn('startup', 'mixed_split_abi', dict(per_apk={a['file']: sorted(a['native']) for a in apks if a['native']}),
             'Select only the original configuration splits for a single supported device ABI.')

    has_wear = False
    for apk in apks:
        for metadata in apk['standalone']:
            if metadata.get('value') == 'false':
                features.append(dict(kind='companion declaration', name=metadata['name'],
                                     status='proprietary or external', detail='Declares non-standalone operation.'))
                warn('feature', 'wear_companion_declared', metadata,
                     'Check the publisher’s supported phone pairing and companion requirements.')
        for lib in apk['libraries']:
            name = lib['name']
            if lib['kind'] == 'uses-library' and name == WEAR and args.layer:
                status = 'implemented by the layer'
                has_wear = True
            elif lib['kind'] == 'uses-library' and name in (args.libraries or set()):
                status = 'proprietary or external' if name == WEAR else 'provided by phone Android'
                has_wear |= name == WEAR
            elif name == WEAR or (name or '').startswith('com.google.'):
                status = 'proprietary or external'
            else:
                status = 'unknown'
            lib['status'] = status
            present = status == 'implemented by the layer' or (lib['kind'] == 'uses-library' and name in (args.libraries or set()))
            lib['target_presence'] = ('present' if present else 'absent' if lib['kind'] == 'uses-library'
                                      and args.libraries is not None else 'unverified')
            features.append({'kind': 'library declaration', **{k: v for k, v in lib.items() if k != 'kind'},
                             'library_kind': lib['kind']})
            if present:
                continue
            if lib['required'] is not False:
                missing = lib['kind'] == 'uses-library' and args.libraries is not None
                blocked |= missing
                uncertain |= not missing
                warn('installation', 'required_library_missing' if missing else 'required_library_unverified', lib,
                     'Check Package Manager for this exact library, or use a supported build or Wear device.')
            else:
                warn('feature', 'optional_library_unverified', lib,
                     'Test the app’s unavailable path on the target; use the supported device for that feature.')
        for feature in apk['features']:
            name = feature['name']
            if name and name in (args.features or set()):
                feature['status'] = 'provided by phone Android'
            elif name and args.features is not None:
                feature['status'] = 'unavailable hardware' if name.startswith('android.hardware.') else 'unknown'
                warn('feature', 'feature_absent', feature,
                     'Use a device advertising this feature. A required feature can filter Play distribution even if adb installs the APK.')
            else:
                feature['status'] = 'unknown'
                if feature['required'] is not False:
                    warn('feature', 'required_feature_unverified', feature,
                         'Compare with pm list features; verify the app’s fallback and store availability.')
            features.append({'kind': 'manifest feature', **feature})
        for comp in apk['components']:
            if comp['exported'] is None and comp['intent_filters'] and comp['kind'] != 'provider':
                uncertain = True
                warn('installation', 'exported_unresolved', comp['name'],
                     'Verify the effective exported declaration against this target SDK.')
            for surface in comp['surfaces']:
                features.append(dict(kind='hosted service', name=comp['name'], surface=surface,
                                     status='proprietary or external'))
                warn('feature', 'surface_host_required', {'component': comp['name'], 'surface': surface},
                     'Use an authorized compatible host; this layer does not display hosted surfaces.')
            for route in comp['card_emulation']:
                evidence = dict(component=comp['name'], route=route, permission=comp['permission'])
                features.append(dict(kind='NFC service declaration', name=comp['name'], route=route,
                                     status='proprietary or external'))
                warn('feature', 'nfc_service_route_unverified', evidence,
                     'Verify the supported Android NFC route and authorization. A service declaration and device '
                     'feature flags do not establish card provisioning, credential access, or payment eligibility.')

    groups = {key: [] for key in ('android_framework', 'androidx_wear', 'wear_shared_library',
                                  'google_play_services', 'other')}
    unsupported_symbols = partial_symbols = False
    for owner, symbols in sorted(all_refs.items()):
        if not owner.startswith('L') or not owner.endswith(';'):
            continue
        name = owner[1:-1].replace('/', '.')
        if name.startswith(('android.', 'dalvik.', 'java.', 'javax.')):
            group = 'android_framework'
        elif name.startswith(('androidx.wear.', 'android.support.wearable.')):
            group = 'androidx_wear'
        elif name.startswith(WEAR + '.'):
            group = 'wear_shared_library'
        elif name.startswith('com.google.android.gms.'):
            group = 'google_play_services'
        else:
            group = 'other'
        if owner in defined:
            status = 'bundled in the APK'
        elif group == 'android_framework' and owner in args.platform_types:
            status = 'provided by phone Android'
        elif group == 'wear_shared_library' and args.layer and has_wear and name == WEAR_TYPE:
            status = 'implemented by the layer'
            partial_symbols = True
        elif group in ('wear_shared_library', 'google_play_services'):
            status = 'proprietary or external'
        else:
            status = 'unknown'
        members_ = []
        for member in sorted(symbols):
            member_status = status
            if status == 'implemented by the layer' and member not in MAPPED:
                member_status = 'unknown'
            elif status in ('provided by phone Android', 'bundled in the APK'):
                # A class definition does not prove resolution of inherited members.
                member_status = 'unknown'
            members_.append(dict(symbol=member, status=member_status))
        if group == 'wear_shared_library' and owner not in defined and (not has_wear or status == 'proprietary or external'
                                                or any(m['status'] == 'unknown' for m in members_)):
            unsupported_symbols = True
            warn('startup', 'wear_symbol_unverified', dict(owner=name, members=[m['symbol'] for m in members_
                                                                              if m['status'] != 'implemented by the layer']),
                 'Compare with the supported API matrix. Test the actual call path on the target or use a Wear device.')
        groups[group].append(dict(type=name, defined_in_apk=owner in defined, status=status, members=members_))
    if args.platform_types:
        missing_framework = [r['type'] for r in groups['android_framework']
                             if r['status'] == 'unknown' and r['type'].startswith('android.')]
        if missing_framework:
            unsupported_symbols = True
            warn('startup', 'android_type_not_in_public_sdk', missing_framework,
                 'Check whether the type is a hidden API or missing from the exact phone runtime; validate the call on-device.')
    if groups['google_play_services']:
        warn('feature', 'gms_client_references', len(groups['google_play_services']),
             'Bundled client code does not provide GMS or authorize its services. Use an officially supported environment.')
    if partial_symbols:
        features.append(dict(kind='wear-api behavior', name=WEAR_TYPE, status='unavailable hardware',
                             detail='Supported queries link but phone button metadata is unavailable (null).'))
    for gap in gaps:
        warn('startup', 'dex_inventory_incomplete', gap, 'Use a DEX inspector supporting this format.')

    launcher = [dict(apk=a['file'], **c) for a in apks for c in a['components'] if c['launcher']]
    launchable = any(c['enabled'] is True and c['exported'] is True and not c['permission'] for c in launcher)
    if not launchable:
        warn('launcher', 'no_public_launcher', [c['name'] for c in launcher],
             'Check for an enabled exported MAIN/LAUNCHER activity or use the documented host.')
    return dict(schema_version=1, package=base['package'], version_name=base['version_name'],
                version_code=base['version_code'], version_code_major=base['version_code_major'],
                min_sdk=base['min_sdk'], target_sdk=base['target_sdk'], signing_sha256=base['signing_sha256'],
                target=dict(sdk=args.sdk, abi=args.abi, layer_profile=args.layer,
                            features_snapshot=args.features is not None, libraries_snapshot=args.libraries is not None),
                apks=apks, native_abi=dict(all=all_abis, common=common_abis, matching=abi_match, status=abi_status),
                watch=dict(declarations=[f for f in features if f['name'] == 'android.hardware.type.watch'],
                           standalone=[m for a in apks for m in a['standalone']]),
                launcher_entries=launcher, dex_references=groups,
                dex_evidence='symbol table IDs and class definitions; not reflection strings or proof of execution',
                forecast=dict(installation='blocked' if blocked else 'unverified requirements' if uncertain else 'no known blocker',
                              launcher_discovery='declared public entry' if launchable else 'no confirmed public entry',
                              startup='blocked at install' if blocked else 'linkage needs review' if unsupported_symbols or gaps else 'runtime unverified',
                              features=features), warnings=warnings)


def read_snapshot(path, prefix):
    if path is None:
        return None
    lines = Path(path).read_text().splitlines()
    if not lines or not all(line.startswith(prefix) for line in lines):
        raise ValueError(f'expected nonempty adb pm output with {prefix!r} lines')
    return {line[len(prefix):].split('=', 1)[0] for line in lines}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    parser.add_argument('--sdk', type=int, default=36)
    parser.add_argument('--abi', default='arm64-v8a', help='comma-separated device abilist')
    parser.add_argument('--layer', action='store_true', help='assume the 0.1 module is mounted at boot')
    parser.add_argument('--features-file', help='adb shell pm list features output')
    parser.add_argument('--libraries-file', help='adb shell pm list libraries output')
    parser.add_argument('--format', choices=('json', 'text'), default='text')
    sdk = os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
    parser.add_argument('--apkanalyzer', default=f'{sdk}/cmdline-tools/latest/bin/apkanalyzer' if sdk else 'apkanalyzer')
    parser.add_argument('--apksigner', default=f'{sdk}/build-tools/{os.environ.get("BUILD_TOOLS_VERSION", "36.0.0")}/apksigner' if sdk else 'apksigner')
    parser.add_argument('--android-jar', type=Path, help='trusted public SDK stub JAR for the target SDK')
    args = parser.parse_args()
    args.abi = sorted(set(args.abi.split(',')))
    if not 24 <= args.sdk <= 100 or not set(args.abi) <= ABI_ELF.keys():
        parser.error('expected a numeric target SDK (24–100) and known target ABIs')
    try:
        args.features = read_snapshot(args.features_file, 'feature:')
        args.libraries = read_snapshot(args.libraries_file, 'library:')
        args.platform_types = set()
        stub = args.android_jar or (Path(sdk) / f'platforms/android-{args.sdk}/android.jar' if sdk else None)
        if stub and (args.android_jar or stub.is_file()):
            with zipfile.ZipFile(stub) as jar:
                args.platform_types = {'L' + n[:-6] + ';' for n in jar.namelist() if n.endswith('.class')}
        with tempfile.TemporaryDirectory(prefix='petal-wear-inspect-') as work:
            report = inventory(args.input, args, Path(work))
    except (OSError, ValueError, ET.ParseError, zipfile.BadZipFile, RuntimeError, EOFError,
            struct.error, IndexError, subprocess.TimeoutExpired, zlib.error) as exc:
        parser.exit(2, 'inspection failed: ' + ascii(str(exc)) + '\n')
    if args.format == 'json':
        print(json.dumps(report, indent=2, sort_keys=True, ensure_ascii=True))
    else:
        print(f'{ascii(report["package"])} · SDK {ascii(report["min_sdk"])}–{ascii(report["target_sdk"])}')
        for key, value in report['forecast'].items():
            if key != 'features':
                print(f'{key}: {value}')
        for warning in report['warnings']:
            print(f'[{warning["stage"]}] {warning["code"]}: {ascii(warning["trigger"])}. {warning["resolution"]}')
        print('\nInventory:')
        for key, value in report.items():
            if key not in {'warnings', 'forecast'}:
                print(f'{key}: {json.dumps(value, indent=2, sort_keys=True, ensure_ascii=True)}')
        print('feature forecasts: ' + json.dumps(report['forecast']['features'], indent=2, ensure_ascii=True))


if __name__ == '__main__':
    main()
