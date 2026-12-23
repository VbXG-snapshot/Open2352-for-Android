// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

class CtdbReleasePolicyTest {
    @Test fun unconfiguredReleaseHasNoServiceAndRejectsCleartextForEveryProtocol() {
        assertFalse(CtdbDirectConsent.available)
        assertNull(CtdbLookupRepository().service)
        for (protocol in listOf(0, 2, 3)) failure(Kind.PROTOCOL) {
            CtdbService(URI("http://192.0.2.1:23520/"), "fixture", protocol)
        }
    }
}
