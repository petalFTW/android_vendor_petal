// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.petalos.wearcompat.LocalWearProvider;

public final class RouteProvider extends LocalWearProvider {
    private final AtomicInteger count = new AtomicInteger();

    @Override protected String clientPackage() { return "org.petalos.wearfixture.route.client"; }
    @Override protected boolean supports(String capability) { return "phone_counter".equals(capability); }

    @Override protected byte[] onRequest(String path, byte[] payload) {
        if (!"/counter/increment".equals(path) || payload.length != 1 || payload[0] != 1) return null;
        return Integer.toString(count.incrementAndGet()).getBytes(StandardCharsets.UTF_8);
    }
}
