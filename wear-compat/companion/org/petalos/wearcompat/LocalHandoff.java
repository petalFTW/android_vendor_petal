// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import java.util.UUID;

/** A foreground activity-for-result transport for cooperating apps on the same phone. */
public final class LocalHandoff {
    private static final String PREFIX = "org.petalos.wearcompat.handoff.";
    private static final String VERSION = PREFIX + "VERSION";
    private static final String TOKEN = PREFIX + "TOKEN";
    private static final String DECISION = PREFIX + "DECISION";
    private static final int PROTOCOL_VERSION = 1;

    public enum Launch { STARTED, ON_WATCH, UNAVAILABLE, NOT_AUTHORIZED }
    public enum Decision { ACCEPTED, DECLINED, CANCELED, INVALID }

    private LocalHandoff() {}

    public static String newToken() { return UUID.randomUUID().toString(); }

    /** Call from a foreground Activity. Persist the token and use a dedicated request code. */
    public static Launch launch(Activity client, int requestCode, ComponentName peer,
            String action, String token) {
        if (!validToken(token)) throw new IllegalArgumentException("Invalid request token");
        PackageManager pm = client.getPackageManager();
        if (!isSupported(client)) return Launch.ON_WATCH;
        int signer = pm.checkSignatures(client.getPackageName(), peer.getPackageName());
        if (signer == PackageManager.SIGNATURE_UNKNOWN_PACKAGE) return Launch.UNAVAILABLE;
        if (signer != PackageManager.SIGNATURE_MATCH) return Launch.NOT_AUTHORIZED;
        Intent request = envelope(token).setAction(action).setComponent(peer);
        try {
            client.startActivityForResult(request, requestCode);
            return Launch.STARTED;
        } catch (ActivityNotFoundException e) {
            return Launch.UNAVAILABLE;
        } catch (SecurityException e) {
            return Launch.NOT_AUTHORIZED;
        }
    }

    public static boolean isSupported(Activity activity) {
        return !activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH);
    }

    /** Reject unexpected callers and malformed requests before presenting review UI. */
    public static String receive(Activity peer, String clientPackage, String action) {
        if (!clientPackage.equals(peer.getCallingPackage())
                || peer.getPackageManager().checkSignatures(peer.getPackageName(), clientPackage)
                        != PackageManager.SIGNATURE_MATCH) return null;
        Intent request = peer.getIntent();
        return action.equals(request.getAction()) ? readToken(request) : null;
    }

    /** Return an explicit decision. Back navigation uses Android's ordinary cancellation result. */
    public static void complete(Activity peer, String token, Decision decision) {
        if (!validToken(token) || (decision != Decision.ACCEPTED && decision != Decision.DECLINED)) {
            throw new IllegalArgumentException("Invalid handoff result");
        }
        peer.setResult(Activity.RESULT_OK, envelope(token).putExtra(DECISION, decision.name()));
        peer.finish();
    }

    public static Decision result(String expectedToken, int resultCode, Intent data) {
        if (!validToken(expectedToken)) return Decision.INVALID;
        if (resultCode == Activity.RESULT_CANCELED) return Decision.CANCELED;
        if (resultCode != Activity.RESULT_OK || !expectedToken.equals(readToken(data))) {
            return Decision.INVALID;
        }
        try {
            String decision = data.getStringExtra(DECISION);
            if (Decision.ACCEPTED.name().equals(decision)) return Decision.ACCEPTED;
            if (Decision.DECLINED.name().equals(decision)) return Decision.DECLINED;
        } catch (android.os.BadParcelableException ignored) {
            // A malformed result is not an acceptance.
        }
        return Decision.INVALID;
    }

    private static Intent envelope(String token) {
        return new Intent().putExtra(VERSION, PROTOCOL_VERSION).putExtra(TOKEN, token);
    }

    private static String readToken(Intent data) {
        try {
            if (data == null || data.getIntExtra(VERSION, -1) != PROTOCOL_VERSION) return null;
            String token = data.getStringExtra(TOKEN);
            return validToken(token) ? token : null;
        } catch (android.os.BadParcelableException e) {
            return null;
        }
    }

    private static boolean validToken(String token) {
        if (token == null || token.length() != 36) return false;
        try {
            return UUID.fromString(token).toString().equals(token);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
