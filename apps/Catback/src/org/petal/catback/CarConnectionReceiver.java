package org.petal.catback;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

// bt acl hits manifest receivers, car connects -> start, leaves -> stop soon.
// presence service is legacy now, we never observe so it stays quiet
public final class CarConnectionReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        // old builds left cdm scanning for the car, cdm brings that back every boot. shut it up
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            CarLink.quiet(context);
            return;
        }
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (device == null || !CarLink.isHeadUnit(context, device)) return;
        CarLink.quiet(context);
        try {
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(intent.getAction())) CarLink.connect(context, device.getAddress());
            else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(intent.getAction())) CarLink.disconnected(context, device.getAddress());
        } catch (RuntimeException e) { Log.w("Catback", "Could not reach the projection service from background", e); }
    }
}
