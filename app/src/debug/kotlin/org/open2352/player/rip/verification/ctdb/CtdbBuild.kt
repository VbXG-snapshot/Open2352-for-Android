// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.net.URI
import org.open2352.player.BuildConfig

internal object CtdbBuild {
    const val ORIGIN = "http://192.168.31.241:23520/"
    const val OPERATOR = "本地 NAS 管理员"
    const val PROTOCOL = 3
    val client: CtdbLookupClient by lazy {
        if (BuildConfig.CTDB_BASE_URL.isEmpty()) CtdbDirectClient() else CtdbLanClient()
    }
    fun permissionRequired(context: Context) = Build.VERSION.SDK_INT >= 37 &&
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

    fun requestPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= 37 && context is Activity)
            context.requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 1007)
    }

    fun isTestService(origin: URI, operator: String, protocol: Int) =
        BuildConfig.DEBUG && BuildConfig.CTDB_BASE_URL + "/" == ORIGIN && origin.toASCIIString() == ORIGIN &&
            operator == OPERATOR && protocol == PROTOCOL
}
