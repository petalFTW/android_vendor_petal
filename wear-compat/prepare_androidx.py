# SPDX-License-Identifier: Apache-2.0
"""Package the BoxInsetLayout widget from the trusted AndroidX Wear 1.4.0-alpha02 AAR."""
import io
from pathlib import Path
import re
import sys
from xml.etree import ElementTree as ET
import zipfile

aar, stage = map(Path, sys.argv[1:])
(stage / 'res/values').mkdir(parents=True)
(stage / 'assets').mkdir()
with zipfile.ZipFile(aar) as artifact:
    (stage / 'assets/androidx-wear-LICENSE.txt').write_bytes(
        artifact.read('META-INF/androidx/wear/wear/LICENSE.txt'))
    source = ET.fromstring(artifact.read('res/values/values.xml'))
    styleable = source.find('./declare-styleable[@name="BoxInsetLayout_Layout"]')
    if styleable is None:
        raise ValueError('AndroidX AAR is missing the expected BoxInsetLayout resources')
    resources = ET.Element('resources')
    resources.append(styleable)
    ET.ElementTree(resources).write(stage / 'res/values/widget.xml', encoding='utf-8')
    with zipfile.ZipFile(io.BytesIO(artifact.read('classes.jar'))) as classes:
        with zipfile.ZipFile(stage / 'widget.jar', 'w') as widget:
            for name in sorted(classes.namelist()):
                if re.fullmatch(r'androidx/wear/widget/BoxInsetLayout(?:\$[\w$]+)?\.class', name):
                    widget.writestr(zipfile.ZipInfo(name), classes.read(name))
