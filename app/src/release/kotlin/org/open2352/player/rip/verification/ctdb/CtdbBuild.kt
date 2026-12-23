// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI

internal object CtdbBuild {
    val client: CtdbLookupClient by lazy { CtdbDirectClient() }
    fun isTestService(origin: URI, operator: String, protocol: Int) = false
    fun permissionRequired(context: android.content.Context) = false
    fun requestPermission(context: android.content.Context) = Unit
}
