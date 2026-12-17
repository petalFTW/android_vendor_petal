// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.provider.Settings;
import android.util.Log;

import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lives in the watch profile. Phone-side Watch app binds it to set the profile up and to install or remove
 * watch apps here, so the installs belong to the watch user and to us (microG checks the installer).
 */
public class WatchAgentService extends Service {
    static final int TX_SETUP = IBinder.FIRST_CALL_TRANSACTION;
    static final int TX_INSTALL = IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_UNINSTALL = IBinder.FIRST_CALL_TRANSACTION + 2;
    static final int TX_IMPORT_ACCOUNT = IBinder.FIRST_CALL_TRANSACTION + 3;
    // callback -> phone side
    static final int TX_RESULT = IBinder.FIRST_CALL_TRANSACTION;

    static final String ROLE_SETTING = "petal_wear_role";

    private static final String ACTION_RESULT = "org.petalos.wearcompat.INSTALL_RESULT";
    private static final AtomicInteger REQUESTS = new AtomicInteger(1);
    private static final Map<Integer, IBinder> PENDING = new ConcurrentHashMap<>();
    /** system install confirm waiting for a foreground activity in this user to launch it */
    static volatile Intent pendingConfirm;

    @Override
    public IBinder onBind(Intent intent) {
        String role = Settings.Secure.getString(getContentResolver(), ROLE_SETTING);
        if (!WatchProfile.isWatchUser(this) && !"watch".equals(role)) {
            Log.w(WatchProfile.TAG, "agent bound outside the watch profile, refusing");
            return null;
        }
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                // non-exported, but belt and braces: only our own app from the phone side
                if (Binder.getCallingUid() % 100000 != Process.myUid() % 100000) throw new SecurityException("nope");
                switch (code) {
                    case TX_SETUP:
                        reply.writeString(setup());
                        return true;
                    case TX_INSTALL: {
                        int count = data.readInt();
                        String[] names = new String[count];
                        ParcelFileDescriptor[] fds = new ParcelFileDescriptor[count];
                        for (int i = 0; i < count; i++) {
                            names[i] = data.readString();
                            fds[i] = data.readFileDescriptor();
                        }
                        IBinder callback = data.readStrongBinder();
                        reply.writeString(install(names, fds, callback));
                        return true;
                    }
                    case TX_IMPORT_ACCOUNT:
                        reply.writeString(importAccount(data.readString()));
                        return true;
                    case TX_UNINSTALL: {
                        String pkg = data.readString();
                        IBinder callback = data.readStrongBinder();
                        reply.writeString(uninstall(pkg, callback));
                        return true;
                    }
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
    }

    /** flag this user as the watch node; petal microG follows the setting live */
    private String setup() {
        try {
            Settings.Secure.putString(getContentResolver(), ROLE_SETTING, "watch");
        } catch (Exception e) {
            return "can't mark the profile as a watch: " + e.getMessage();
        }
        // poke microG's wearable service so the watch node dials the phone right now
        Intent wear = new Intent("com.google.android.gms.wearable.BIND").setPackage("com.google.android.gms");
        android.content.ServiceConnection kick = new android.content.ServiceConnection() {
            @Override
            public void onServiceConnected(android.content.ComponentName n, IBinder b) {
            }

            @Override
            public void onServiceDisconnected(android.content.ComponentName n) {
            }
        };
        try {
            if (bindService(wear, kick, BIND_AUTO_CREATE)) {
                new android.os.Handler(getMainLooper()).postDelayed(() -> {
                    try {
                        unbindService(kick);
                    } catch (Exception ignored) {
                    }
                }, 10000);
            }
        } catch (Exception e) {
            Log.w(WatchProfile.TAG, "microG wearable not reachable from the watch profile", e);
        }
        return null;
    }

    /** asks watch-side microG (it watches this setting) to pull the account from the phone; blocks up to 20s */
    private String importAccount(String name) {
        if (name == null) return "no account picked";
        String nonce = Long.toHexString(System.nanoTime());
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        String[] result = new String[1];
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // only microG gets to tell us how it went
                String[] pkgs = getPackageManager().getPackagesForUid(getSentFromUid());
                if (pkgs == null || !java.util.Arrays.asList(pkgs).contains("com.google.android.gms")) return;
                if (!nonce.equals(intent.getStringExtra("nonce"))) return;
                result[0] = intent.getStringExtra("result");
                done.countDown();
            }
        };
        android.os.HandlerThread thread = new android.os.HandlerThread("account-import");
        thread.start();
        registerReceiver(receiver, new android.content.IntentFilter("org.petalos.wearcompat.ACCOUNT_IMPORT_RESULT"),
                null, new android.os.Handler(thread.getLooper()), Context.RECEIVER_EXPORTED);
        try {
            Settings.Secure.putString(getContentResolver(), "petal_wear_account_import", nonce + "|" + name);
            if (!done.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                return "the watch's Google services didn't answer (is the phone link up?)";
            }
            return "ok".equals(result[0]) ? null : result[0];
        } catch (Exception e) {
            return "can't reach the watch's Google services: " + e.getMessage();
        } finally {
            unregisterReceiver(receiver);
            thread.quitSafely();
        }
    }

    private String install(String[] names, ParcelFileDescriptor[] fds, IBinder callback) {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER);
        try {
            int sessionId = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                byte[] buf = new byte[1 << 16];
                for (int i = 0; i < names.length; i++) {
                    try (InputStream in = new FileInputStream(fds[i].getFileDescriptor());
                         OutputStream out = session.openWrite(names[i], 0, fds[i].getStatSize())) {
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        session.fsync(out);
                    }
                    fds[i].close();
                }
                session.commit(statusSender(callback));
            }
            return null;
        } catch (Exception e) {
            Log.w(WatchProfile.TAG, "install session failed", e);
            return "install failed: " + e.getMessage();
        }
    }

    private String uninstall(String pkg, IBinder callback) {
        if (pkg == null || !pkg.endsWith(WearApkRepacker.SUFFIX)) return "only watch apps can be removed here";
        try {
            getPackageManager().getPackageInstaller().uninstall(pkg, statusSender(callback));
            return null;
        } catch (Exception e) {
            return "remove failed: " + e.getMessage();
        }
    }

    private android.content.IntentSender statusSender(IBinder callback) {
        int request = REQUESTS.getAndIncrement();
        PENDING.put(request, callback);
        Intent intent = new Intent(ACTION_RESULT).setClass(this, InstallResult.class).putExtra("request", request);
        return PendingIntent.getBroadcast(this, request, intent, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender();
    }

    /** PackageInstaller status lands here, then goes back across to the phone-side app */
    public static class InstallResult extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            int request = intent.getIntExtra("request", -1);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // not privileged (adb-installed build): system wants a confirm tap. a background receiver can't
                // pop it, so park it and ask the phone side to bring our profile activity to the front
                pendingConfirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                IBinder callback = PENDING.get(request);
                if (callback != null) send(callback, 2, null);
                return;
            }
            IBinder callback = PENDING.remove(request);
            if (callback == null) return;
            send(callback, status == PackageInstaller.STATUS_SUCCESS ? 1 : 0, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
        }

        private static void send(IBinder callback, int code, String message) {
            Parcel data = Parcel.obtain();
            try {
                data.writeInt(code);
                data.writeString(message);
                callback.transact(TX_RESULT, data, null, IBinder.FLAG_ONEWAY);
            } catch (RemoteException e) {
                Log.w(WatchProfile.TAG, "phone side went away before the result", e);
            } finally {
                data.recycle();
            }
        }
    }
}
