// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat;

import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.os.Bundle;
import android.os.Looper;
import android.os.RemoteException;
import java.io.IOException;

/** Discovers a cooperating local companion or selects the app's ordinary paired-device route. */
public final class WearRouter {
    public static final String APP_CATEGORY = "org.petalos.wearcompat.category.WEAR_APP";
    static final String DISCOVER = "org.petalos.wearcompat.discover.v1";
    static final String REQUEST = "org.petalos.wearcompat.request.v1";
    static final String PAYLOAD = "payload";
    static final int MAX_PAYLOAD = 64 * 1024;

    public interface Node {
        String id();
        boolean isLocal();
        byte[] request(String path, byte[] payload) throws IOException;
    }

    /** Implement using the real provider's supported discovery API, or return null for no node. */
    public interface PairedDiscovery {
        Node find(String capability) throws IOException;
    }

    private final Context context;
    private final String peerPackage;
    private final String authority;
    private final PairedDiscovery paired;

    public WearRouter(Context context, String peerPackage, String authority, PairedDiscovery paired) {
        this.context = context.getApplicationContext();
        this.peerPackage = peerPackage;
        this.authority = authority;
        this.paired = paired;
    }

    /** Call on a worker thread. A missing local node may fall back; a sent request never does. */
    public Node find(String capability) throws IOException {
        workerThread();
        if (!validName(capability)) throw new IllegalArgumentException("Invalid capability");
        if (!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH)) {
            try (ContentProviderClient client = openLocal()) {
                if (client != null) {
                    Bundle response = client.call(DISCOVER, capability, null);
                    if (response != null && response.getBoolean("supported")) return new LocalNode();
                }
            } catch (RemoteException e) {
                throw new IOException("Local companion discovery failed", e);
            }
        }
        return paired == null ? null : paired.find(capability);
    }

    private ContentProviderClient openLocal() {
        PackageManager pm = context.getPackageManager();
        ProviderInfo info = pm.resolveContentProvider(authority, 0);
        if (info == null) return null;
        if (!peerPackage.equals(info.packageName)
                || pm.checkSignatures(context.getPackageName(), info.packageName)
                        != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("Local companion is not the expected signed package");
        }
        return context.getContentResolver().acquireUnstableContentProviderClient(authority);
    }

    private final class LocalNode implements Node {
        @Override public String id() { return "petal-local:" + authority; }
        @Override public boolean isLocal() { return true; }

        @Override public byte[] request(String path, byte[] payload) throws IOException {
            workerThread();
            if (!validPath(path) || !validPayload(payload)) {
                throw new IllegalArgumentException("Invalid path or payload");
            }
            try (ContentProviderClient client = openLocal()) {
                if (client == null) throw new IOException("Local companion disconnected");
                Bundle input = new Bundle();
                input.putByteArray(PAYLOAD, payload);
                Bundle response = client.call(REQUEST, path, input);
                byte[] result = response == null ? null : response.getByteArray(PAYLOAD);
                if (!validPayload(result)) throw new IOException("Local companion rejected the request");
                return result;
            } catch (RemoteException e) {
                throw new IOException("Local request did not complete", e);
            }
        }
    }

    static boolean validName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 128;
    }

    static boolean validPath(String path) {
        return path != null && path.startsWith("/") && path.length() <= 256;
    }

    static boolean validPayload(byte[] bytes) { return bytes != null && bytes.length <= MAX_PAYLOAD; }

    private static void workerThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("Wear companion calls require a worker thread");
        }
    }
}
