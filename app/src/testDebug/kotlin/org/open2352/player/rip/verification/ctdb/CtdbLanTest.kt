// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import org.junit.Assert.*
import org.junit.Test

class CtdbLanTest {
    @Test fun installedDebugRepositoryHasAnIsolatedReadOnlyServiceWithoutEnablingV2() {
        val repo = CtdbLookupRepository()
        assertTrue("Debug must expose the reviewed service", CtdbDirectConsent.available)
        assertTrue(repo.readOnly)
        assertFalse(CtdbDirectPolicy.directLookupAllowed)
        assertFalse(CtdbDirectPolicy.directRecoveryDownloadAllowed)
        val service = requireNotNull(repo.service)
        assertEquals("http://192.168.31.241:23520/", service.origin.toASCIIString())
        assertNotEquals(0, service.protocol)
        assertNotEquals(CtdbMirror.PROTOCOL, service.protocol)
        assertNotEquals(mirrorDraft().service.id, service.id)
    }
}
