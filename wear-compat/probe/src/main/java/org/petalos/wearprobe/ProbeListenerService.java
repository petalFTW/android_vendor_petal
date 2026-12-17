// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearprobe;

import android.os.Process;
import android.util.Log;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.DataEvent;
import com.google.android.gms.wearable.DataEventBuffer;
import com.google.android.gms.wearable.DataMapItem;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.WearableListenerService;

import java.nio.charset.StandardCharsets;

/** the "other side": answers pings, logs whatever lands */
public class ProbeListenerService extends WearableListenerService {
    static final String TAG = "PetalWearProbe";

    static String who() {
        return "u" + Process.myUserHandle().hashCode();
    }

    @Override
    public Task<byte[]> onRequest(String nodeId, String path, byte[] data) {
        String body = data == null ? "" : new String(data, StandardCharsets.UTF_8);
        Log.i(TAG, "PROBE_EVENT request " + path + " from " + nodeId + " body=" + body + " at " + who());
        if (path.equals("/petal/fail")) {
            return Tasks.forException(new IllegalStateException("asked to fail, so failing"));
        }
        return Tasks.forResult(("pong:" + who() + ":" + body).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void onMessageReceived(MessageEvent event) {
        String body = event.getData() == null ? "" : new String(event.getData(), StandardCharsets.UTF_8);
        Log.i(TAG, "PROBE_EVENT message " + event.getPath() + " from " + event.getSourceNodeId() + " body=" + body + " at " + who());
    }

    @Override
    public void onChannelOpened(com.google.android.gms.wearable.ChannelClient.Channel channel) {
        Log.i(TAG, "PROBE_EVENT channel opened " + channel.getPath() + " at " + who());
        if (!channel.getPath().equals("/petal/channel")) return;
        new Thread(() -> {
            try {
                com.google.android.gms.wearable.ChannelClient cc = com.google.android.gms.wearable.Wearable.getChannelClient(this);
                java.io.InputStream in = Tasks.await(cc.getInputStream(channel));
                byte[] got = ProbeActivity.readAll(in);
                java.io.OutputStream out = Tasks.await(cc.getOutputStream(channel));
                out.write(("got:" + ProbeActivity.sha(got)).getBytes(StandardCharsets.UTF_8));
                out.close();
                Log.i(TAG, "PROBE_EVENT channel echoed " + got.length + " bytes at " + who());
            } catch (Exception e) {
                Log.i(TAG, "PROBE_EVENT channel side failed " + e + " at " + who());
            }
        }).start();
    }

    @Override
    public void onDataChanged(DataEventBuffer events) {
        for (DataEvent event : events) {
            if (event.getDataItem().getUri().getPath().startsWith("/petal/asset/") && event.getType() == DataEvent.TYPE_CHANGED) {
                com.google.android.gms.wearable.DataMap map = DataMapItem.fromDataItem(event.getDataItem()).getDataMap();
                com.google.android.gms.wearable.Asset asset = map.getAsset("blob");
                String want = map.getString("sha");
                try {
                    com.google.android.gms.wearable.DataClient.GetFdForAssetResponse fd = Tasks.await(
                            com.google.android.gms.wearable.Wearable.getDataClient(this).getFdForAsset(asset), 20, java.util.concurrent.TimeUnit.SECONDS);
                    byte[] got = ProbeActivity.readAll(fd.getInputStream());
                    Log.i(TAG, "PROBE_EVENT asset " + got.length + " bytes sha=" + ProbeActivity.sha(got) + (ProbeActivity.sha(got).equals(want) ? " MATCH" : " MISMATCH want=" + want) + " at " + who());
                } catch (Exception e) {
                    Log.i(TAG, "PROBE_EVENT asset fetch failed " + e + " at " + who());
                }
                continue;
            }
            String v = DataMapItem.fromDataItem(event.getDataItem()).getDataMap().getString("v");
            Log.i(TAG, "PROBE_EVENT data " + (event.getType() == DataEvent.TYPE_CHANGED ? "changed " : "deleted ")
                    + event.getDataItem().getUri() + " v=" + v + " at " + who());
        }
    }
}
