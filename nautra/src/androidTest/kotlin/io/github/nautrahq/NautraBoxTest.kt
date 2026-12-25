// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NautraBoxTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var scratch: File
    private lateinit var image: Image
    private lateinit var server: ServerSocket
    private val port get() = server.localPort

    @Before fun setUp() {
        scratch = Files.createTempDirectory(context.cacheDir.toPath(), "test").toFile()
        val tar = scratch.resolve("probe.tar")
        InstrumentationRegistry.getInstrumentation().context.assets.open("probe.tar").use { from -> tar.outputStream().use(from::copyTo) }
        image = Image(tar)
        // answers each connection with "pong"
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            try { while (true) server.accept().let { c -> thread(isDaemon = true) { c.use { it.getInputStream().read(ByteArray(100)); it.getOutputStream().write("pong\n".toByteArray()) } } } } catch (_: IOException) {}
        }
    }

    @After fun tearDown() {
        server.close()
        scratch.deleteRecursively()
    }

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(60.seconds, block) }
    private fun probe(vararg arguments: String) = listOf("/bin/probe", *arguments)

    @Test fun runsAProgramWithItsEnvironment() = test {
        val r = NautraBox(context, image, environment = mapOf("WHO" to "nautra")).run(probe("hello"))
        assertEquals("hello from nautra\n", r.text)
        assertEquals(0, r.exitCode)
    }

    @Test fun givesTheExitCodeAndStandardError() = test {
        val r = NautraBox(context, image).run(probe("exit", "7"))
        assertEquals(7, r.exitCode)
        assertEquals("", r.text)
        assertEquals("leaving\n", r.standardError.decodeToString())
    }

    @Test fun talksWhileItRuns() = test {
        val p = NautraBox(context, image).start(probe("upper"))
        val output: ReceiveChannel<Output> = p.output.produceIn(this)
        p.write("one\n".toByteArray()) // before the program is up
        assertEquals("ONE\n", output.receive().text)
        p.write("two\n".toByteArray())
        assertEquals("TWO\n", output.receive().text)
        p.closeInput()
        assertEquals(0, p.exitCode())
        assertNull(output.receiveCatching().getOrNull())
    }

    @Test fun takesALargeInputWhole() = test {
        assertEquals("3000001\n", NautraBox(context, image).run(probe("count"), ByteArray(3_000_001) { 65 }).text)
    }

    @Test fun keepsItsStorageAndLeavesOutWhatIsExcluded() = test {
        val directory = scratch.resolve("kept")
        val box = NautraBox(context, image, storage = Storage(directory, "/data", excluding = listOf("passing")))
        assertEquals(0, box.run(probe("put", "still here")).exitCode)
        assertEquals("still here", directory.resolve("sub/kept").readText())
        assertEquals(listOf("sub", "sub/kept"), directory.walk().drop(1).map { it.relativeTo(directory).path }.sorted().toList())
        assertEquals("still here\n", box.run(probe("get")).text)
    }

    @Test fun withoutStorageNothingIsKept() = test {
        val box = NautraBox(context, image)
        assertEquals(0, box.run(probe("put", "x")).exitCode)
        assertEquals(1, box.run(probe("get")).exitCode)
    }

    @Test fun saysWhenItsStorageFails() = test {
        val file = scratch.resolve("a file").apply { writeText("x") }
        val failure = runCatching { NautraBox(context, image, storage = Storage(file, "/data")).run(probe("put", "x")) }.exceptionOrNull()
        assertTrue("$failure", failure is NautraException.StorageFailed)
    }

    @Test fun storageNeverLeavesItsDirectory() {
        val directory = scratch.resolve("in").apply { mkdirs() }
        val outside = scratch.resolve("outside").apply { mkdirs() }
        outside.resolve("secret").writeText("s")
        Files.createSymbolicLink(directory.resolve("link").toPath(), outside.toPath())
        directory.resolve(".nautra-passing-1").writeText("half")
        val store = Store(Storage(directory, "/data"))
        val x = "x".toByteArray()
        for (path in listOf("../out", "a/../../out", "/out", "", "link/new", "link")) store.write(path, x)
        store.remove("link/secret")
        store.remove("../outside")
        assertEquals(setOf("in", "outside", "probe.tar"), scratch.list()!!.toSet())
        assertEquals(listOf("secret"), outside.list()!!.toList())
        store.write("a/b", x)
        val all = store.load()
        assertEquals(setOf("a", "a/b"), all.keys)
        assertArrayEquals(x, all["a/b"])
        store.remove("a")
        assertFalse(directory.resolve("a").exists())
    }

    @Test fun reachesOnlyWhatItIsAllowed() = test {
        val allowed = NautraBox(context, image, network = Network(listOf(Network.Endpoint("pong.example", port, "127.0.0.1"))))
        assertEquals("pong\n", allowed.run(probe("dial", "pong.example:$port")).text)
        // the right host at another port
        val refused = Collections.synchronizedList(mutableListOf<Refusal>())
        val other = if (port == 9) 10 else 9
        assertEquals(1, allowed.run(probe("dial", "pong.example:$other"), onRefusal = refused::add).exitCode)
        assertEquals(listOf(Refusal(Refusal.Kind.PORT, "pong.example", other)), refused)
        refused.clear()
        // no network at all
        assertEquals(1, NautraBox(context, image).run(probe("dial", "example.com:443"), onRefusal = refused::add).exitCode)
        assertTrue("$refused", refused.any { it.kind == Refusal.Kind.NAME && it.host.startsWith("example.com") })
    }

    @Test fun hearsEveryAnswer() = test {
        val box = NautraBox(context, image, network = Network(listOf(Network.Endpoint("pong.example", port, "127.0.0.1"))))
        List(3) { async { repeat(8) { assertEquals("pong\n", box.run(probe("dial", "pong.example:$port")).text) } } }.awaitAll()
    }

    @Test fun anAllowedNameDoesNotLeadToThisDevice() {
        val refused = mutableListOf<Refusal>()
        val wire = Wire(emptySet(), refused::add)
        assertThrows(IOException::class.java) { wire.connect(Network.Endpoint("localhost", port)) }
        assertEquals(1, refused.size)
        assertEquals(Refusal.Kind.ADDRESS to "localhost", refused[0].kind to refused[0].host)
        assertTrue("$refused", refused[0].address in listOf("127.0.0.1", "::1"))
        // unless the address is written out
        wire.connect(Network.Endpoint("localhost", port, "127.0.0.1")).close()
        wire.connect(Network.Endpoint("127.0.0.1", port)).close()
        assertEquals(1, refused.size)
    }

    @Test fun knowsWhichAddressesArePublic() {
        fun isPublic(a: String) = Addresses.isPublic(Addresses.parse(a)!!)
        for (a in listOf("1.1.1.1", "8.8.8.8", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "64:ff9b::808:808")) assertTrue(a, isPublic(a))
        for (a in listOf("127.0.0.1", "10.1.2.3", "172.31.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "255.255.255.255",
            "::1", "::", "::ffff:127.0.0.1", "fe80::1", "fd00:ec2::254", "ff02::1", "2002:7f00:1::", "64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe", "64:ff9b:1::808:808")) assertFalse(a, isPublic(a))
        assertNull(Addresses.parse("example.com"))
    }

    @Test fun canBeEndedAndRunsSeveralAtOnce() = test {
        val box = NautraBox(context, image, environment = mapOf("WHO" to "x"))
        val held = listOf(box.start(probe("wait")), box.start(probe("spin"))) // one that never waits holds nobody up
        assertNotNull(withTimeoutOrNull(20.seconds) { held[1].output.first() })
        val a = async { box.run(probe("hello")) }
        val b = async { box.run(probe("exit", "3")) }
        assertEquals(0, a.await().exitCode)
        assertEquals(3, b.await().exitCode)
        for (p in held) {
            assertTrue(p.isRunning)
            p.terminate()
            assertTrue(runCatching { p.exitCode() }.exceptionOrNull() is NautraException.Terminated)
        }
        assertEquals("hello from x\n", box.run(probe("hello")).text)
    }

    @Test fun cancellingARunEndsIt() = test {
        assertNull(withTimeoutOrNull(300.milliseconds) { NautraBox(context, image).run(probe("wait")) })
    }

    @Test fun saysWhatIsMissing() = test {
        val nowhere = File("/nowhere.tar")
        assertEquals(nowhere, assertThrows(NautraException.UnreadableLayer::class.java) { NautraBox(context, Image(nowhere)).start(listOf("/x")) }.layer)
        assertThrows(IllegalArgumentException::class.java) { NautraBox(context, image).start(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { Network.Endpoint("a.example", 0) }
        assertThrows(IllegalArgumentException::class.java) { Network.Endpoint("a.example", 443, "b.example") }
        assertEquals(127, NautraBox(context, image).run(listOf("/bin/none")).exitCode)
    }
}
