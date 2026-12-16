// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip

import org.open2352.player.rip.secure.AudioErrorEvidence

/** Worker-owned immutable snapshot, delivered before terminal cleanup notification. */
data class RipJobResult @JvmOverloads constructor(val audioErrors: AudioErrorEvidence, val normallyCompleted: Boolean,
    val cacheProbe: org.open2352.player.rip.secure.LocalCacheProbeResult? = null,
    val verificationJobId: String? = null)
