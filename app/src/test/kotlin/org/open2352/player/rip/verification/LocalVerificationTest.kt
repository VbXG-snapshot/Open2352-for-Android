package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import java.util.concurrent.CancellationException

class LocalVerificationTest {
    @get:Rule val temp = TemporaryFolder()
    private fun run(offset: String, tracks: Int = 1, ar: Boolean = true, stop: Boolean = false,
                    lookup: LocalVerification.LookupProvider? = null): String {
        val store = VerificationJobStore(temp.root)
        val id = store.begin(listOf(VerificationTrack(1, 0, 100, true))).use {
            it.beginTrack(1)
            it.write(ByteArray(235200))
            it.published("content://audio/42", "quality=1")
            val layout = if (tracks == 1) "1:16:0|170:16:100" else "1:16:0|2:16:100|170:16:200"
            it.commit("v=1;generation=7;mode=SafeLocalConsistency;policy=AllowLocalConsistency;source=original;offset=$offset;ar=$ar;ctdb=true;failed=0;layout=$layout")
        }
        return store.acquire(id)!!.use {
            if (lookup == null) LocalVerification.report(it) { stop }
            else LocalVerification.compare(it, { stop }, lookup)
        }
    }

    @Test fun independentReferencesDoNotConflateMismatchAndNetworkErrors() {
        val report = run("0") { op ->
            if (op.database == VerificationDatabase.CTDB) throw java.io.IOException("offline")
            org.open2352.player.rip.verification.net.LookupResult(org.open2352.player.rip.verification.net.LookupStatus.OK,
                listOf(org.open2352.player.rip.verification.net.Reference(1, 0, 2, 7, 0)))
        }
        assertTrue(report, report.contains("V2 匹配，置信度 7"))
        assertTrue(report.contains("CTDB 网络失败"))
        val missed = run("0") { op ->
            if (op.database == VerificationDatabase.CTDB) org.open2352.player.rip.verification.net.LookupResult(
                org.open2352.player.rip.verification.net.LookupStatus.NO_REFERENCE, emptyList())
            else org.open2352.player.rip.verification.net.LookupResult(org.open2352.player.rip.verification.net.LookupStatus.OK,
                listOf(org.open2352.player.rip.verification.net.Reference(1, 12, 1, 8, 0)))
        }
        assertTrue(missed.contains("V1 不匹配"))
        assertTrue(missed.contains("CTDB 未收录"))
    }

    @Test fun reportsActualOfflineChecksumsNotMatches() {
        val result = run("0")
        assertTrue(result, result.contains("V1=00000000 V2=00000000"))
        assertTrue(result.contains("CTDBID="))
        assertTrue(result.contains("未获准"))
        assertTrue(result.contains("content://audio/42"))
        assertFalse(result.contains("匹配成功"))
    }
    @Test fun noOffsetOrMissingTrackCannotProduceFalseMatch() {
        val result = run("unknown", 2)
        assertTrue(result.contains("偏移未知"))
        assertTrue(result.contains("覆盖不足"))
        assertFalse(result.contains("CTDBID="))
        assertFalse(run("0", ar = false).contains("AccurateRip"))
    }
    @Test fun cancellationNeverProducesReport() {
        assertThrows(CancellationException::class.java) { run("0", stop = true) }
    }
}
