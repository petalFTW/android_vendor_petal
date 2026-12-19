package com.android.server.cell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Host-only test. Compile alongside the framework's CellRegistry.java. */
public final class RegistryTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static void expectCorrupt(Path path, byte[] data) throws IOException {
        Files.write(path, data);
        try {
            new CellRegistry(path);
            throw new AssertionError("Accepted damaged registry");
        } catch (IOException expected) {
            check(Arrays.equals(data, Files.readAllBytes(path)));
        }
    }

    public static void main(String[] args) throws IOException {
        Path dir = Files.createTempDirectory("cell-test");
        Path file = dir.resolve("registry");
        Path interrupted = dir.resolve("petal-cells-test.tmp");
        String pkg = "org.petalos.cellprobe.b";
        String key = "10101:100:signer";
        try {
            CellRegistry first = new CellRegistry(file);
            check(first.packages().isEmpty() && !Files.exists(file));
            check(!CellRegistry.validPackage("../bad"));
            first.register(pkg, key);
            String id = first.status(pkg, key);
            check(id.contains("registered id="));
            Files.write(interrupted, new byte[]{1});
            CellRegistry reopened = new CellRegistry(file);
            check(id.equals(reopened.status(pkg, key)));
            reopened.register(pkg, key);
            check(id.equals(reopened.status(pkg, key)));
            for (String changed : new String[]{null, "10102:100:signer", "10101:200:signer",
                    "10101:100:different"}) {
                check(reopened.status(pkg, changed).equals(pkg + " stale"));
            }
            String reinstall = "10101:200:signer";
            reopened.register(pkg, reinstall);
            check(!id.equals(new CellRegistry(file).status(pkg, reinstall)));
            reopened.register("org.example.second", key);
            reopened.remove(pkg);
            check(new CellRegistry(file).packages().equals(java.util.Set.of("org.example.second")));
            byte[] good = Files.readAllBytes(file);
            expectCorrupt(file, Arrays.copyOf(good, good.length - 1));
            expectCorrupt(file, Arrays.copyOf(good, good.length + 1));
            good[good.length - 5] ^= 1;
            expectCorrupt(file, good);
            expectCorrupt(file, new byte[0]);
            expectCorrupt(file, new byte[1024 * 1024]);
            System.out.println("Registry persistence, identity and corruption checks passed");
        } finally {
            Files.deleteIfExists(interrupted);
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }
}
