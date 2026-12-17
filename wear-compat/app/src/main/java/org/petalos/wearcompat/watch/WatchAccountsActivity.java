// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import android.accounts.AccountManager;
import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

/**
 * Stands in for Wear OS home's "add account" screen (com.google.android.clockwork.home.accounts.ADD_ACCOUNTS).
 * Wear apps like Wallet fire it straight at the system and crash on a phone where nothing answers.
 * Here it just runs the normal Google sign-in for the watch profile (microG's authenticator).
 */
public class WatchAccountsActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            AccountManager.get(this).addAccount("com.google", null, null, null, this, future -> finish(), null);
        } catch (Exception e) {
            Log.w(WatchProfile.TAG, "no google sign-in on the watch", e);
            finish();
        }
    }
}
