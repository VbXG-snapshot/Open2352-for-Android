// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI
import org.open2352.player.rip.secure.VerificationDiscLayout

/** Repository boundary only. A lookup adapter has no recovery capability or credential API. */
internal interface CtdbLookupClient {
    val service: CtdbService?
    val readOnly: Boolean
    val handoffMillis: Long get() = 0L
    val cacheMillis: Long get() = 0L
    fun now(): Long = System.currentTimeMillis()
    fun authorize(access: CtdbDirectAccess)
    fun endpoint(layout: VerificationDiscLayout): URI
    fun query(layout: VerificationDiscLayout, access: CtdbDirectAccess): CtdbDirectClient.Response
}
