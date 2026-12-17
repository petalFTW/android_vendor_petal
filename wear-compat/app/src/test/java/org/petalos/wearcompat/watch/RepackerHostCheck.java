// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import java.io.FileOutputStream;
import java.util.Collections;
import java.util.zip.ZipFile;

/** host check: java WearApkRepacker IN.apk OUT.apk -> unsigned repack + report. diffed against the python tool */
public final class RepackerHostCheck {
    public static void main(String[] args) throws Exception {
        try (ZipFile in = new ZipFile(args[0]); FileOutputStream out = new FileOutputStream(args[1])) {
            WearApkRepacker.Report r = WearApkRepacker.repack(in, out, Collections.singletonList(new byte[]{1, 2, 3}));
            System.out.println("package     " + r.oldPackage + " -> " + r.newPackage);
            r.permissions.forEach((k, v) -> System.out.println("permission  " + k + " -> " + v));
            r.authorities.forEach((k, v) -> System.out.println("authority   " + k + " -> " + v));
        }
    }
}
