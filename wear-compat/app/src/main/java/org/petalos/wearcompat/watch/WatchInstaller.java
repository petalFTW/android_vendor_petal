// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.UserHandle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.security.auth.x500.X500Principal;

/** A wear apk (or bundle) in, a renamed + re-signed watch twin installed in the watch profile out. Blocking. */
final class WatchInstaller {
    private static final String KEY_ALIAS = "petal_watch_repack";

    /** user-facing failure, message is shown as-is */
    static final class InstallError extends Exception {
        InstallError(String message) {
            super(message);
        }
    }

    static final class Result {
        String label;
        String packageName;
        boolean pairedWithPhoneApp;
    }

    private final Context context;
    private final File work;

    WatchInstaller(Context context) {
        this.context = context;
        this.work = new File(context.getCacheDir(), "watch-install");
    }

    Result install(Uri source, UserHandle watch) throws InstallError {
        deleteRecursive(work);
        if (!work.mkdirs()) throw new InstallError("Couldn't make room to prepare the app.");
        try {
            List<File> apks = unpack(copyIn(source));
            File base = pickBase(apks);
            PackageManager pm = context.getPackageManager();
            PackageInfo archive = pm.getPackageArchiveInfo(base.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (archive == null) throw new InstallError("That file isn't an app Android can read.");
            if (archive.packageName.endsWith(WearApkRepacker.SUFFIX)) throw new InstallError("That app is already prepared for this watch.");
            Signature[] signers = archive.signingInfo == null ? null : archive.signingInfo.getApkContentsSigners();
            if (signers == null || signers.length == 0) throw new InstallError("That app isn't signed, so it can't be trusted.");

            Result result = new Result();
            result.packageName = archive.packageName;
            result.label = archive.applicationInfo != null ? String.valueOf(pm.getApplicationLabel(archive.applicationInfo)) : archive.packageName;
            result.pairedWithPhoneApp = checkTwin(pm, archive.packageName, signers);

            List<byte[]> originals = new ArrayList<>();
            for (Signature s : signers) originals.add(s.toByteArray());
            KeyStore.PrivateKeyEntry key = signingKey();
            List<File> ready = new ArrayList<>();
            for (File apk : apks) {
                File unsigned = new File(work, apk.getName() + ".unsigned");
                try (ZipFile in = new ZipFile(apk); OutputStream out = new FileOutputStream(unsigned)) {
                    // the original signer only rides along in base; splits just need the new package name
                    WearApkRepacker.repack(in, out, apk == base ? originals : Collections.emptyList(), !hasWearLib(pm));
                }
                File signed = new File(work, "signed-" + apk.getName());
                sign(unsigned, signed, key);
                ready.add(signed);
            }
            pushToAgent(ready, watch);
            return result;
        } catch (InstallError e) {
            throw e;
        } catch (WearApkRepacker.RepackException e) {
            throw new InstallError("This app can't be prepared for the watch: " + e.getMessage());
        } catch (Exception e) {
            Log.w(WatchProfile.TAG, "install blew up", e);
            throw new InstallError("Installing failed: " + e.getMessage());
        } finally {
            deleteRecursive(work);
        }
    }

    private static boolean hasWearLib(PackageManager pm) {
        String[] libs = pm.getSystemSharedLibraryNames();
        if (libs != null) for (String lib : libs) if ("com.google.android.wearable".equals(lib)) return true;
        return false;
    }

    /** phone twin installed? then the watch half has to come from the same developer, same as real data layer pairing */
    private static boolean checkTwin(PackageManager pm, String packageName, Signature[] watchSigners) throws InstallError {
        PackageInfo phone;
        try {
            phone = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException e) {
            return false; // watch-only app, nothing to pair with
        }
        for (Signature s : watchSigners) {
            if (pm.hasSigningCertificate(packageName, s.toByteArray(), PackageManager.CERT_INPUT_RAW_X509)) return true;
        }
        throw new InstallError("This watch app isn't signed by the same developer as " + phone.applicationInfo.loadLabel(pm)
                + " on your phone, so it won't be connected to it.");
    }

    private File copyIn(Uri source) throws IOException, InstallError {
        File file = new File(work, "source");
        try (InputStream in = context.getContentResolver().openInputStream(source); OutputStream out = new FileOutputStream(file)) {
            if (in == null) throw new InstallError("Couldn't open that file.");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return file;
    }

    /** plain apk, or a bundle (.apks/.apkm/.xapk = zip of apks). keep base + splits this device can use */
    private List<File> unpack(File file) throws IOException, InstallError {
        List<File> apks = new ArrayList<>();
        try (ZipFile zip = new ZipFile(file)) {
            if (zip.getEntry("AndroidManifest.xml") != null) {
                File apk = new File(work, "base.apk");
                if (!file.renameTo(apk)) throw new IOException("rename failed");
                apks.add(apk);
                return apks;
            }
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = new File(entry.getName()).getName();
                if (entry.isDirectory() || !name.endsWith(".apk") || !wantSplit(name)) continue;
                File apk = new File(work, name);
                try (InputStream in = zip.getInputStream(entry); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                apks.add(apk);
            }
        } catch (java.util.zip.ZipException e) {
            throw new InstallError("That file isn't an app or an app bundle.");
        }
        if (apks.isEmpty()) throw new InstallError("No app found in that file.");
        return apks;
    }

    // abi splits for other cpus just fail the install, drop them; everything else is harmless extra
    private static boolean wantSplit(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        String[] abis = {"arm64_v8a", "armeabi_v7a", "x86_64", "x86"};
        for (String abi : abis) {
            if (lower.contains("." + abi + ".") || lower.endsWith(abi + ".apk")) {
                for (String supported : Build.SUPPORTED_ABIS) {
                    if (supported.replace('-', '_').equals(abi)) return true;
                }
                return false;
            }
        }
        return true;
    }

    private static File pickBase(List<File> apks) throws InstallError {
        for (File apk : apks) if (apk.getName().equals("base.apk")) return apk;
        if (apks.size() == 1) return apks.get(0);
        // xapk names base <pkg>.apk and splits config.*.apk; apks/apkm use split_*.apk
        File base = null;
        for (File apk : apks) {
            String n = apk.getName();
            if (n.startsWith("split_") || n.startsWith("config.")) continue;
            if (base != null) throw new InstallError("That bundle has more than one base app.");
            base = apk;
        }
        if (base == null) throw new InstallError("That bundle has no base app.");
        return base;
    }

    /** per-device key in the keystore. lose it (data wipe) and updates of existing watch apps need a reinstall */
    private static KeyStore.PrivateKeyEntry signingKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            Calendar end = Calendar.getInstance();
            end.add(Calendar.YEAR, 30);
            KeyPairGenerator gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .setCertificateSubject(new X500Principal("CN=petalOS Watch, O=petalOS"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotAfter(end.getTime())
                    .build());
            gen.generateKeyPair();
        }
        return (KeyStore.PrivateKeyEntry) ks.getEntry(KEY_ALIAS, null);
    }

    private static void sign(File in, File out, KeyStore.PrivateKeyEntry key) throws Exception {
        PrivateKey privateKey = key.getPrivateKey();
        List<X509Certificate> chain = Collections.singletonList((X509Certificate) key.getCertificate());
        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder("PETAL", privateKey, chain).build();
        new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(in)
                .setOutputApk(out)
                .setMinSdkVersion(Build.VERSION_CODES.R)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build()
                .sign();
    }

    private void pushToAgent(List<File> apks, UserHandle watch) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        String[] failure = new String[1];
        Binder callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != WatchAgentService.TX_RESULT) return false;
                int result = data.readInt();
                if (result == 2) {
                    // confirm needed in the watch profile: open our activity there, it fires the system prompt
                    try {
                        context.getSystemService(android.content.pm.LauncherApps.class).startMainActivity(
                                new android.content.ComponentName(context.getPackageName(), WatchHomeActivity.class.getName()), watch, null, null);
                    } catch (Exception e) {
                        failure[0] = "Couldn't show the install prompt: " + e.getMessage();
                        done.countDown();
                    }
                    return true;
                }
                if (result == 0) failure[0] = data.readString();
                done.countDown();
                return true;
            }
        };
        try (WatchProfile.Agent agent = WatchProfile.connect(context, watch, 15000)) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInt(apks.size());
                for (File apk : apks) {
                    data.writeString(apk.getName().replace("signed-", ""));
                    try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY)) {
                        data.writeFileDescriptor(fd.getFileDescriptor());
                    }
                }
                data.writeStrongBinder(callback);
                agent.binder.transact(WatchAgentService.TX_INSTALL, data, reply, 0);
                String error = reply.readString();
                if (error != null) throw new InstallError(error);
            } finally {
                data.recycle();
                reply.recycle();
            }
            if (!done.await(2, TimeUnit.MINUTES)) throw new InstallError("The watch didn't finish installing in time.");
        }
        if (failure[0] != null) throw new InstallError("The watch rejected the app: " + failure[0]);
    }

    static String setup(Context context, UserHandle watch) throws Exception {
        WatchProfile.installNeeded(context, watch); // idempotent; fixes a half-made profile too
        try (WatchProfile.Agent agent = WatchProfile.connect(context, watch, 30000)) {
            return call(agent.binder, WatchAgentService.TX_SETUP, null);
        }
    }

    static String importAccount(Context context, UserHandle watch, String accountName) throws Exception {
        try (WatchProfile.Agent agent = WatchProfile.connect(context, watch, 30000)) {
            return call(agent.binder, WatchAgentService.TX_IMPORT_ACCOUNT, d -> d.writeString(accountName));
        }
    }

    static String uninstall(Context context, UserHandle watch, String packageName) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        String[] failure = new String[1];
        Binder callback = new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                int result = data.readInt();
                if (result == 2) {
                    try {
                        context.getSystemService(android.content.pm.LauncherApps.class).startMainActivity(
                                new android.content.ComponentName(context.getPackageName(), WatchHomeActivity.class.getName()), watch, null, null);
                        return true;
                    } catch (Exception e) {
                        failure[0] = "Couldn't show the remove prompt: " + e.getMessage();
                    }
                } else if (result == 0) {
                    failure[0] = data.readString();
                }
                done.countDown();
                return true;
            }
        };
        try (WatchProfile.Agent agent = WatchProfile.connect(context, watch, 15000)) {
            String error = call(agent.binder, WatchAgentService.TX_UNINSTALL, d -> {
                d.writeString(packageName);
                d.writeStrongBinder(callback);
            });
            if (error != null) return error;
            done.await(60, TimeUnit.SECONDS);
        }
        return failure[0];
    }

    private interface Writer {
        void write(Parcel p);
    }

    private static String call(IBinder binder, int code, Writer writer) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            if (writer != null) writer.write(data);
            binder.transact(code, data, reply, 0);
            return reply.readString();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
