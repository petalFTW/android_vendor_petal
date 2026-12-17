// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;

public final class CompanionPeerService extends Service {
    private final Messenger receiver = new Messenger(new Handler(Looper.getMainLooper(), request -> {
        if (request.what != CompanionProtocol.DEMO_HANDOFF || request.replyTo == null) return true;
        if (getPackageManager().checkSignatures(Process.myUid(), request.sendingUid)
                != PackageManager.SIGNATURE_MATCH) return true;
        int result = request.arg1 == CompanionProtocol.VERSION
                ? CompanionProtocol.DEMO_ACK : CompanionProtocol.VERSION_UNSUPPORTED;
        try {
            request.replyTo.send(Message.obtain(null, result, CompanionProtocol.VERSION, request.arg2));
        } catch (RemoteException ignored) {
            // The activity can go away before the reply. There is no work to retry.
        }
        return true;
    }));

    @Override public IBinder onBind(Intent intent) {
        return receiver.getBinder();
    }
}
