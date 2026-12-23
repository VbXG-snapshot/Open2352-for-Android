// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.remote

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.net.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import java.util.zip.CRC32

/**
 * Run :server:prepareLoopback first, then set OPEN2352_LOOPBACK_TEST=1 and run
 * :app:testDebugUnitTest --tests '*LoopbackContractTest' --rerun-tasks -x :app:testDebugLegacyUnitTest.
 * No developer credentials, external services or physical disc involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LoopbackContractTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun clientAndWorkerRepairRealBytesAfterLostChunkAcknowledgement() {
        assumeTrue(System.getenv("OPEN2352_LOOPBACK_TEST") == "1")
        val classpath = loopbackClasspath()
        val work = FutureTask {
            // Other tests install a JVM-wide URLStreamHandlerFactory. Keep this transport independent.
            HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(3))
                .build().use { exercise(it, classpath) }
        }
        Thread(work).start()
        work.get(90, TimeUnit.SECONDS)
    }

    private fun loopbackClasspath(): String {
        val directory = File("../build/server/loopback").canonicalFile
        val jars = directory.listFiles().orEmpty().filter { it.isFile && it.extension == "jar" }.sortedBy { it.name }
        val missing = mutableSetOf(
            "LoopbackFixture.class", "Server.class", "DigestWorker.class", "CtdbWorker.class",
            "kotlin/jvm/internal/Intrinsics.class"
        )
        for (file in jars) {
            try {
                JarFile(file).use { jar -> missing.removeAll { jar.getJarEntry(it)?.isDirectory == false } }
            } catch (e: IOException) {
                throw IOException("Cannot read $file; run :server:prepareLoopback", e)
            }
        }
        check(missing.isEmpty()) { "Missing ${missing.joinToString()} in $directory; run :server:prepareLoopback" }
        return jars.joinToString(File.pathSeparator) { it.canonicalPath }
    }

    private fun exercise(client: HttpClient, classpath: String) {
        val sectors = 601
        val clean = ByteArray(sectors * 2352)
        val damaged = clean.copyOf().apply { fill(-1, 300 * 2352, 310 * 2352) }
        val tracks = listOf(VerificationTrack(1, 0, 303, true), VerificationTrack(2, 303, sectors, true))
        val layout = org.open2352.player.rip.secure.VerificationDiscLayout(tracks, sectors)
        val target = Ctdb.Entry(Ctdb.tocId(layout)!!, CRC32().apply { update(clean, 23520, 58 * 23520) }.value, 3)
        val id = VerificationJobStore(temp.root).begin(tracks).use { capture ->
            tracks.forEach {
                capture.beginTrack(it.number)
                capture.write(damaged.copyOfRange(it.beginLba * 2352, it.endLbaExclusive * 2352))
                capture.published("original", "local")
            }
            capture.commit("v=1;source=original;ctdb=true;ar=false;failed=0;layout=1:16:0|2:16:303|170:16:601")
        }
        val token = java.util.UUID.randomUUID().toString()
        val origin = "https://fixture.invalid"
        var port = 0
        var loseReply = true
        var resumed = false
        fun exchange(request: WireRequest): WireResponse {
            check(port in 1..65535 && request.path.startsWith("/v1/"))
            val endpoint = URI("http", null, "127.0.0.1", port, request.path, null, null)
            val builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(10))
                .method(request.method, HttpRequest.BodyPublishers.ofByteArray(request.body))
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            val response = client.send(builder.build()) { info ->
                // The fixture sends fixed-length JSON or at most one complete synthetic disc.
                check(info.headers().firstValueAsLong("Content-Length").orElse(-1) in 0L..clean.size.toLong())
                check(info.headers().allValues("Transfer-Encoding").isEmpty())
                HttpResponse.BodySubscribers.ofByteArray()
            }
            assertEquals(200, response.statusCode())
            assertEquals(endpoint, response.uri())
            if (request.method == "PUT") {
                if (loseReply) { loseReply = false; throw IOException("Lost acknowledgement") }
                resumed = request.headers["Upload-Offset"] == "1048576"
            }
            return WireResponse(response.statusCode(), response.headers().map().mapValues { it.value.single() },
                response.body().inputStream())
        }
        val worker = RemoteRepairWorker.mock(temp.root, origin, token, System::currentTimeMillis, ::exchange)
        val expires = System.currentTimeMillis() + 60000
        val offer = worker.prepare(id, target, sha(clean), expires)
        val server = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", classpath, "LoopbackFixture", temp.newFolder().path, offer.manifest.manifestSha256,
            sha(damaged)).apply { environment()["OPEN2352_TEST_TOKEN"] = token }
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val line = server.inputStream.bufferedReader().use { it.readLine() }
            port = checkNotNull(line?.toIntOrNull()) { "Server not ready: $line" }
            val lookup = VerificationClient.mock(origin, token, System::currentTimeMillis, ::exchange)
            for (db in VerificationDatabase.entries) {
                val op = Lookup(id, db, layout)
                assertEquals(LookupStatus.NOT_AUTHORIZED, lookup.lookup(op, Consent.confirm(op, origin, expires)).status)
            }
            val queue = SubmissionQueue(temp.root)
            val original = org.open2352.player.rip.verification.net.capture(temp.root)
            for (database in VerificationDatabase.entries) {
                val submission = checkNotNull(queue.prepare(original, database))
                val permission = Consent.confirm(submission, origin, expires)
                assertEquals(SubmissionState.PENDING, queue.enqueue(submission, lookup, permission))
                assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(submission.key, lookup, permission))
                val receipt = checkNotNull(SubmissionQueue(temp.root).receipt(submission.key))
                assertEquals(SubmissionReceiptSource.OFFLINE, receipt.source)
                assertEquals(SubmissionState.NOT_AUTHORIZED, receipt.status)
            }
            val session = offer.confirm(true)
            assertThrows(IOException::class.java) { session.uploadOrResume() }
            assertEquals(UploadStatus.QUEUED, session.uploadOrResume())
            assertTrue(resumed)
            var state = session.status()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (state == UploadStatus.QUEUED && System.nanoTime() < deadline) {
                Thread.sleep(100)
                state = session.status()
            }
            assertEquals(UploadStatus.REPAIRED, state)
            assertTrue(session.download().verified)
            assertEquals(UploadStatus.CANCELLED, session.cancel())
        } finally {
            try {
                server.outputStream.close()
                server.waitFor(5, TimeUnit.SECONDS)
            } finally {
                if (server.isAlive) server.destroyForcibly()
            }
        }
    }
}
