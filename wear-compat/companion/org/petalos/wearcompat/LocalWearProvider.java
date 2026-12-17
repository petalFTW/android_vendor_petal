// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/** App-owned endpoint for capabilities and request/reply. Implement handlers with bounded work. */
public abstract class LocalWearProvider extends ContentProvider {
    protected abstract String clientPackage();
    protected abstract boolean supports(String capability);
    /** Return null for unknown paths or rejected requests. Calls may run concurrently. */
    protected abstract byte[] onRequest(String path, byte[] payload);

    @Override public final boolean onCreate() { return true; }

    @Override public final Bundle call(String method, String arg, Bundle extras) {
        String caller = getCallingPackage();
        String self = getContext().getPackageName();
        if (!clientPackage().equals(caller) || getContext().getPackageManager().checkSignatures(self, caller)
                != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("Unauthorized Wear client");
        }
        if (getContext().getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH)) return null;
        Bundle reply = new Bundle();
        if (WearRouter.DISCOVER.equals(method) && WearRouter.validName(arg)) {
            reply.putBoolean("supported", supports(arg));
            return reply;
        }
        if (WearRouter.REQUEST.equals(method) && WearRouter.validPath(arg) && extras != null) {
            byte[] request = extras.getByteArray(WearRouter.PAYLOAD);
            if (!WearRouter.validPayload(request)) return null;
            byte[] result = onRequest(arg, request);
            if (!WearRouter.validPayload(result)) return null;
            reply.putByteArray(WearRouter.PAYLOAD, result);
            return reply;
        }
        return null;
    }

    @Override public final String getType(Uri uri) { return null; }
    @Override public final Cursor query(Uri uri, String[] columns, String selection,
            String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public final Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public final int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public final int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
