// SPDX-License-Identifier: Apache-2.0
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.system.exitProcess

// Receives a read-only stream, never an API credential, filename or upstream address.
object DigestWorker {
    @JvmStatic
    @Throws(Exception::class)
    fun main(args: Array<String>) {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(System.`in`, digest).use { stream ->
            val length = stream.transferTo(OutputStream.nullOutputStream())
            if (length != args[1].toLong() || HexFormat.of().formatHex(digest.digest()) != args[0]) {
                exitProcess(42)
            }
        }
    }
}
