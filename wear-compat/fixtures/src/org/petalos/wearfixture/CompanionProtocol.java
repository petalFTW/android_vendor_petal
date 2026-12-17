// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

final class CompanionProtocol {
    static final String CLIENT_PACKAGE = "org.petalos.wearfixture.companion.client";
    static final String PEER_PACKAGE = "org.petalos.wearfixture.companion.peer";
    static final String PEER_SERVICE = "org.petalos.wearfixture.CompanionPeerService";
    static final String PEER_ACTIVITY = "org.petalos.wearfixture.CompanionPhoneActivity";
    static final String REVIEW_ACTION = "org.petalos.wearfixture.companion.action.REVIEW_TEST_HANDOFF";
    static final int VERSION = 1;
    static final int DEMO_HANDOFF = 1;
    static final int DEMO_ACK = 2;
    static final int VERSION_UNSUPPORTED = 3;

    private CompanionProtocol() {}
}
