// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearprobe;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.PutDataMapRequest;
import com.google.android.gms.wearable.Wearable;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Headless test driver. am start --user N -n org.petalos.wearprobe/.ProbeActivity --es op all
 * every step prints one PROBE_RESULT line so the smoke script can grep pass/fail.
 */
public class ProbeActivity extends Activity {
    private static final String TAG = ProbeListenerService.TAG;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String op = getIntent().getStringExtra("op");
        if (op == null) op = "all";
        String finalOp = op;
        new Thread(() -> {
            run(finalOp);
            runOnUiThread(this::finish);
        }, "probe").start();
    }

    private void result(String step, boolean ok, String detail) {
        Log.i(TAG, "PROBE_RESULT " + step + " " + (ok ? "PASS" : "FAIL") + " " + detail + " at " + ProbeListenerService.who());
    }

    private void run(String op) {
        try {
            if (op.equals("all") || op.equals("nodes")) nodes();
            if (op.equals("all") || op.equals("caps")) caps();
            if (op.equals("all") || op.equals("request")) request();
            if (op.equals("all") || op.equals("fail")) failRequest();
            if (op.equals("all") || op.equals("message")) message();
            if (op.equals("all") || op.equals("data")) data();
            if (op.equals("all") || op.equals("asset")) asset();
            if (op.equals("all") || op.equals("channel")) channel();
        } catch (Throwable t) {
            result(op, false, "crashed: " + t);
        }
    }

    private <T> T await(com.google.android.gms.tasks.Task<T> task) throws Exception {
        return Tasks.await(task, 20, TimeUnit.SECONDS);
    }

    private Node peer() throws Exception {
        CapabilityInfo info = await(Wearable.getCapabilityClient(this).getCapability("petal_probe", CapabilityClient.FILTER_REACHABLE));
        for (Node node : info.getNodes()) {
            if (node.isNearby()) return node;
        }
        return info.getNodes().isEmpty() ? null : info.getNodes().iterator().next();
    }

    private void nodes() {
        try {
            Node local = await(Wearable.getNodeClient(this).getLocalNode());
            List<Node> nodes = await(Wearable.getNodeClient(this).getConnectedNodes());
            StringBuilder sb = new StringBuilder("local=" + local.getDisplayName() + " connected=");
            for (Node n : nodes) sb.append('[').append(n.getDisplayName()).append(" nearby=").append(n.isNearby()).append(']');
            result("nodes", !nodes.isEmpty(), sb.toString());
        } catch (Exception e) {
            result("nodes", false, e.toString());
        }
    }

    private void caps() {
        try {
            CapabilityInfo info = await(Wearable.getCapabilityClient(this).getCapability("petal_probe", CapabilityClient.FILTER_REACHABLE));
            Set<Node> nodes = info.getNodes();
            result("caps", !nodes.isEmpty(), "petal_probe on " + nodes.size() + " node(s)");
        } catch (Exception e) {
            result("caps", false, e.toString());
        }
    }

    private void request() {
        try {
            Node peer = peer();
            if (peer == null) {
                result("request", false, "no peer with petal_probe");
                return;
            }
            String body = "hi-" + System.currentTimeMillis();
            byte[] reply = await(Wearable.getMessageClient(this).sendRequest(peer.getId(), "/petal/ping", body.getBytes(StandardCharsets.UTF_8)));
            String text = new String(reply, StandardCharsets.UTF_8);
            result("request", text.startsWith("pong:") && text.endsWith(body) && !text.contains(":" + ProbeListenerService.who() + ":"), "reply=" + text);
        } catch (Exception e) {
            result("request", false, e.toString());
        }
    }

    private void failRequest() {
        try {
            Node peer = peer();
            if (peer == null) {
                result("fail", false, "no peer");
                return;
            }
            await(Wearable.getMessageClient(this).sendRequest(peer.getId(), "/petal/fail", new byte[0]));
            result("fail", false, "remote failure came back as success");
        } catch (Exception e) {
            // a failed remote handler has to surface as a failed task, not a hang
            result("fail", !(e instanceof java.util.concurrent.TimeoutException), "errored as expected: " + e.getClass().getSimpleName());
        }
    }

    private void message() {
        try {
            Node peer = peer();
            if (peer == null) {
                result("message", false, "no peer");
                return;
            }
            Integer id = await(Wearable.getMessageClient(this).sendMessage(peer.getId(), "/petal/msg", ("msg-from-" + ProbeListenerService.who()).getBytes(StandardCharsets.UTF_8)));
            result("message", id != null, "sent id=" + id);
        } catch (Exception e) {
            result("message", false, e.toString());
        }
    }

    static byte[] blob(int size, String seed) {
        byte[] b = new byte[size];
        new java.util.Random(seed.hashCode()).nextBytes(b);
        return b;
    }

    static String sha(byte[] b) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    // 300k blob: bigger than one binder chunk, so the link's chunking gets exercised too
    private void asset() {
        try {
            String seed = "asset-" + System.currentTimeMillis();
            byte[] bytes = blob(300 * 1024, seed);
            PutDataMapRequest req = PutDataMapRequest.create("/petal/asset/" + ProbeListenerService.who());
            req.getDataMap().putAsset("blob", com.google.android.gms.wearable.Asset.createFromBytes(bytes));
            req.getDataMap().putString("v", seed);
            req.getDataMap().putString("sha", sha(bytes));
            req.setUrgent();
            com.google.android.gms.wearable.DataItem item = await(Wearable.getDataClient(this).putDataItem(req.asPutDataRequest()));
            result("asset", item != null, "put 300k sha=" + sha(bytes));
        } catch (Exception e) {
            result("asset", false, e.toString());
        }
    }

    private void channel() {
        try {
            Node peer = peer();
            if (peer == null) {
                result("channel", false, "no peer");
                return;
            }
            com.google.android.gms.wearable.ChannelClient cc = Wearable.getChannelClient(this);
            com.google.android.gms.wearable.ChannelClient.Channel ch = await(cc.openChannel(peer.getId(), "/petal/channel"));
            java.io.OutputStream out = await(cc.getOutputStream(ch));
            byte[] bytes = blob(200 * 1024, "chan");
            out.write(bytes);
            out.close();
            java.io.InputStream in = await(cc.getInputStream(ch));
            String echoed = new String(readAll(in), StandardCharsets.UTF_8);
            await(cc.close(ch));
            result("channel", echoed.equals("got:" + sha(bytes)), "echo=" + echoed);
        } catch (Exception e) {
            result("channel", false, e.toString());
        }
    }

    static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private void data() {
        try {
            PutDataMapRequest req = PutDataMapRequest.create("/petal/data/" + ProbeListenerService.who());
            req.getDataMap().putString("v", "val-" + System.currentTimeMillis());
            req.setUrgent();
            com.google.android.gms.wearable.DataItem item = await(Wearable.getDataClient(this).putDataItem(req.asPutDataRequest()));
            result("data", item != null, "put " + (item == null ? null : item.getUri()));
        } catch (Exception e) {
            result("data", false, e.toString());
        }
    }
}
