// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat;

import android.content.Context;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import java.io.IOException;
import java.util.Comparator;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Optional adapter to the installed provider's public Wearable Data Layer SDK. */
public final class PlayWearDiscovery implements WearRouter.PairedDiscovery {
    private final Context context;

    public PlayWearDiscovery(Context context) { this.context = context.getApplicationContext(); }

    @Override public WearRouter.Node find(String capability) throws IOException {
        Node remote = await(Wearable.getCapabilityClient(context)
                .getCapability(capability, CapabilityClient.FILTER_REACHABLE)).getNodes().stream()
                .min(Comparator.comparing((Node node) -> !node.isNearby()).thenComparing(Node::getId))
                .orElse(null);
        if (remote == null) return null;
        final String id = remote.getId();
        return new WearRouter.Node() {
            @Override public String id() { return id; }
            @Override public boolean isLocal() { return false; }
            @Override public byte[] request(String path, byte[] payload) throws IOException {
                if (!WearRouter.validPath(path) || !WearRouter.validPayload(payload)) {
                    throw new IllegalArgumentException("Invalid path or payload");
                }
                byte[] reply = await(Wearable.getMessageClient(context).sendRequest(id, path, payload));
                if (!WearRouter.validPayload(reply)) throw new IOException("Invalid paired-device reply");
                return reply;
            }
        };
    }

    private static <T> T await(Task<T> task) throws IOException {
        try {
            return Tasks.await(task, 15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Wear provider call interrupted", e);
        } catch (ExecutionException | TimeoutException | CancellationException e) {
            throw new IOException("Wear provider did not complete the call", e);
        }
    }
}
