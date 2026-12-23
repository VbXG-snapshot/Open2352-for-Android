// SPDX-License-Identifier: Apache-2.0
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.HexFormat

/** Test-only JVM fixture: the pinned 601-sector silent disc with a ten-sector burst. */
internal object LoopbackFixture {
    private fun sha(bytes: ByteArray): String = HexFormat.of().formatHex(Server.digest().digest(bytes))

    @JvmStatic
    fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val token = System.getenv("OPEN2352_TEST_TOKEN")
        val raw = ByteArray(188160)
        val syndrome = Files.write(root.resolve("reference"), raw, CREATE_NEW)
        val size = 601 * 2352
        val ref = CtdbWorker.Reference(syndrome, size.toLong(), 0x4d7a5233L, sha(raw), sha(ByteArray(size)))
        val key = Store.Binding(Server.hash(token), args[1], args[2])
        Server(root, 0, setOf(token), System::currentTimeMillis, null, 1000, mapOf(key to ref)).use { server ->
            println(server.port())
            System.`in`.read() // Parent closes stdin even on a failed test.
        }
    }
}
