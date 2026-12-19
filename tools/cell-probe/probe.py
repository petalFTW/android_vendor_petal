"""Run `python3 probe.py build`, then `python3 probe.py isolated` on an unlocked
test phone. The latter runs a baseline, isolation, and rollback. Both device
modes install test APKs and grant image access on user 0. Emergency recovery:
adb shell cmd package petalcell probe-off
"""
import argparse
import os
import re
import select
import time
from pathlib import Path
import subprocess
import tempfile
import uuid
import zipfile
from contextlib import contextmanager

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
OUT = ROOT / 'out/petal-cell-probe'
SDK = ROOT / 'prebuilts/sdk/36/public/android.jar'
KEY = ROOT / 'build/make/target/product/security'
BASE = 'org.petalos.cellprobe'


def run(*cmd):
    subprocess.run(cmd, check=True)


def build():
    OUT.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=OUT) as tmp:
        tmp = Path(tmp)
        run('javac', '--release', '11', '-classpath', SDK, '-d', tmp, HERE / 'Probe.java')
        run('d8', '--min-api', '33', '--lib', SDK, '--output', tmp, *tmp.rglob('*.class'))
        for role in ('a', 'b'):
            package = BASE + '.' + role
            raw = tmp / (role + '.apk')
            apk = OUT / raw.name
            run('aapt2', 'link', '-I', SDK, '--manifest', HERE / 'AndroidManifest.xml',
                '--rename-manifest-package', package, '--rename-instrumentation-target-package',
                package, '-o', raw)
            with zipfile.ZipFile(raw, 'a') as z:
                z.write(tmp / 'classes.dex', 'classes.dex', zipfile.ZIP_DEFLATED)
            aligned = tmp / (role + '-aligned.apk')
            run('zipalign', '4', raw, aligned)
            run('apksigner', 'sign', '--key', KEY / 'testkey.pk8', '--cert',
                KEY / 'testkey.x509.pem', '--out', apk, aligned)
            run('apksigner', 'verify', apk)
            print('Verified', apk)


def shell(*args):
    proc = subprocess.run(['adb', 'shell', *args], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, timeout=60, text=True)
    if proc.returncode:
        raise RuntimeError(f'{args}: {proc.stdout}')
    return proc.stdout


def cell(expected, *args):
    output = shell('cmd', 'package', 'petalcell', *args)
    if not any(line.startswith(expected) for line in output.splitlines()):
        raise RuntimeError(f'Unexpected response to {args}: {output}')


@contextmanager
def session():
    # Never enable without a working recovery command. Only remove the test
    # registration if this invocation created it.
    package = BASE + '.b'
    previous = shell('cmd', 'package', 'petalcell', 'status', package).splitlines()
    created = package + ' unregistered' in previous
    if not created and not any(line.startswith(package + ' registered id=') for line in previous):
        raise RuntimeError('Stale probe registration. Inspect and disable it before retrying.')
    try:
        if created:
            cell(package + ' registered id=', 'enable', package)
        cell('probe armed', 'probe-on')
        cell('probe armed', 'probe-status')
        yield
    finally:
        cell('probe off', 'probe-off')
        cell('probe off', 'probe-status')
        if created:
            cell(package + ' unregistered', 'disable', package)


def withdraw_live(token):
    package = BASE + '.b'
    args = ['adb', 'shell', 'am', 'instrument', '--user', '0', '-w', '-r',
            '-e', 'id', token, '-e', 'op', 'hold', '-e', 'color', '0', package + '/' + BASE + '.Probe']
    with subprocess.Popen(args, stdout=subprocess.PIPE) as proc:
        try:
            output = b''
            deadline = time.monotonic() + 15
            while not (ready := re.search(rb'mountedPid=(\d+)\s', output)):
                if not select.select([proc.stdout], [], [], max(0, deadline - time.monotonic()))[0]:
                    raise TimeoutError('No probe readiness report')
                chunk = os.read(proc.stdout.fileno(), 4096)
                if not chunk:
                    raise RuntimeError(output.decode(errors='replace'))
                output += chunk
            pid = ready[1].decode()
            if shell('pidof', package).strip() != pid:
                raise RuntimeError('Probe was not alive before withdrawal')
            start = time.monotonic()
            cell('probe off', 'probe-off')
            while pid in shell('ps', '-A', '-o', 'PID').split():
                if time.monotonic() - start > 2:
                    raise RuntimeError('Probe still alive after withdrawal')
                time.sleep(.05)
            print(f'Live withdrawal: PID {pid} gone after {time.monotonic() - start:.3f}s')
        finally:
            if proc.poll() is None:
                proc.terminate()


def test(isolated):
    token = uuid.uuid4().hex
    if shell('am', 'get-current-user').strip() != '0' or shell(
            'am', 'get-started-user-state', '0').strip() != 'RUNNING_UNLOCKED':
        raise RuntimeError('Unlock and switch to the primary user first')
    if isolated:
        cell('probe off', 'probe-off')
        cell('probe off', 'probe-status')
    for role in ('a', 'b'):
        run('adb', 'install', '--user', '0', '-t', '-r', '-g', OUT / (role + '.apk'))

    def probe(role, op, color=-65536):
        print(role, op, flush=True)
        output = shell('am', 'instrument', '--user', '0', '-w', '-r',
            '-e', 'id', token, '-e', 'op', op, '-e', 'color', str(color),
            BASE + '.' + role + '/' + BASE + '.Probe')
        if 'INSTRUMENTATION_RESULT: probe=PASS' not in output or 'INSTRUMENTATION_CODE: -1' not in output:
            raise RuntimeError(output)

    try:
        print('Baseline: A and B must both see the personal image')
        probe('a', 'write')
        probe('b', 'read')
        if isolated:
            with session():
                print('Private view: B must see only its own image at the same path')
                probe('b', 'absent')
                try:
                    probe('b', 'write', -16776961)
                    shell('am', 'force-stop', '--user', '0', BASE + '.b')
                    probe('b', 'read', -16776961)
                    probe('a', 'read')
                finally:
                    probe('b', 'cleanup')
                withdraw_live(token)
            print('Rollback: B must see the original image again')
            probe('b', 'read')
        probe('a', 'read')
    finally:
        probe('a', 'cleanup')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['build', 'baseline', 'isolated'])
    mode = parser.parse_args().mode
    if mode == 'build':
        build()
    else:
        test(mode == 'isolated')
        print(mode, 'PASS')
