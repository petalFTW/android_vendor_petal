// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;
import org.petalos.wearcompat.LocalHandoff;

public final class CompanionClientActivity extends Activity {
    private static final int PHONE_RESULT = 1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> finishRequest("Timed out waiting for the local simulator.");
    private TextView status;
    private Button handoff;
    private Request connection;
    private String pendingResult;
    private int sequence;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout column = Screen.column(this);
        Screen.text(column, "Local companion simulator · demo data only");
        pendingResult = state == null ? null : state.getString("pendingResult");
        status = Screen.text(column, state == null ? "Disconnected" : state.getString("status", "Disconnected"));
        handoff = new Button(this);
        handoff.setText("Send test handoff");
        handoff.setEnabled(pendingResult == null);
        handoff.setOnClickListener(view -> beginRequest());
        column.addView(handoff);
    }

    private void beginRequest() {
        if (pendingResult != null) return;
        release();
        if (!LocalHandoff.isSupported(this)) {
            finishRequest("Local handoff is only available on the phone.");
            return;
        }
        int signer = getPackageManager().checkSignatures(getPackageName(), CompanionProtocol.PEER_PACKAGE);
        if (signer == PackageManager.SIGNATURE_UNKNOWN_PACKAGE) {
            finishRequest("Companion unavailable. Install the local simulator APK and retry.");
            return;
        }
        if (signer != PackageManager.SIGNATURE_MATCH) {
            finishRequest("Companion rejected: signing certificate differs.");
            return;
        }
        Request request = new Request(++sequence);
        Intent intent = new Intent().setClassName(CompanionProtocol.PEER_PACKAGE, CompanionProtocol.PEER_SERVICE);
        connection = request;
        try {
            if (!bindService(intent, request, BIND_AUTO_CREATE)) {
                finishRequest("Companion unavailable. Check that the simulator service is enabled.");
                return;
            }
        } catch (SecurityException e) {
            finishRequest("Companion connection not authorized.");
            return;
        }
        status.setText("Connecting to local simulator…");
        main.postDelayed(timeout, 5000);
    }

    private final class Request implements ServiceConnection {
        private final int id;

        Request(int id) { this.id = id; }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            if (connection != this) return;
            Messenger reply = new Messenger(new Handler(Looper.getMainLooper(), message -> {
                if (connection != this || message.arg2 != id) return true;
                if (getPackageManager().checkSignatures(Process.myUid(), message.sendingUid)
                        != PackageManager.SIGNATURE_MATCH) return true;
                if (message.what == CompanionProtocol.DEMO_ACK && message.arg1 == CompanionProtocol.VERSION) {
                    openPhoneReview();
                } else if (message.what == CompanionProtocol.VERSION_UNSUPPORTED) {
                    finishRequest("Companion protocol version unsupported. Update both demo apps together.");
                }
                return true;
            }));
            Message message = Message.obtain(null, CompanionProtocol.DEMO_HANDOFF, CompanionProtocol.VERSION, id);
            message.replyTo = reply;
            try {
                new Messenger(service).send(message);
            } catch (RemoteException e) {
                onServiceDisconnected(name);
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (connection == this) finishRequest("Companion disconnected. Retry the test handoff.");
        }

        @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }

        @Override public void onNullBinding(ComponentName name) {
            if (connection == this) finishRequest("Companion service did not accept the connection.");
        }
    }

    private void openPhoneReview() {
        release();
        pendingResult = LocalHandoff.newToken();
        handoff.setEnabled(false);
        status.setText("Waiting for the phone-side choice…");
        switch (LocalHandoff.launch(this, PHONE_RESULT,
                new ComponentName(CompanionProtocol.PEER_PACKAGE, CompanionProtocol.PEER_ACTIVITY),
                CompanionProtocol.REVIEW_ACTION, pendingResult)) {
            case STARTED: break;
            case ON_WATCH: resultFinished("Local handoff is only available on the phone."); break;
            case NOT_AUTHORIZED: resultFinished("Phone review is not authorized."); break;
            case UNAVAILABLE: resultFinished("Phone review is unavailable. Update or enable the simulator APK."); break;
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PHONE_RESULT || pendingResult == null) return;
        LocalHandoff.Decision decision = LocalHandoff.result(pendingResult, resultCode, data);
        if (decision == LocalHandoff.Decision.INVALID) {
            resultFinished("Phone returned an invalid test result.");
        } else {
            resultFinished("Phone returned: " + decision.name().toLowerCase(Locale.ROOT) + ".");
        }
    }

    private void resultFinished(String result) {
        pendingResult = null;
        handoff.setEnabled(true);
        finishRequest(result);
    }

    private void finishRequest(String result) {
        release();
        status.setText(result);
        Log.i("PetalCompanion", result);
    }

    private void release() {
        main.removeCallbacks(timeout);
        Request request = connection;
        connection = null;
        if (request != null) unbindService(request);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("pendingResult", pendingResult);
        state.putString("status", status.getText().toString());
    }

    @Override protected void onPause() {
        if (connection != null) finishRequest("Test handoff canceled while in the background.");
        super.onPause();
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
