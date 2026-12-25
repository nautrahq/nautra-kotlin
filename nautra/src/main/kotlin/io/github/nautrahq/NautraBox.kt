// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration

/**
 * Runs Linux programs (arm64) inside the app, with exactly what it is given: an image, the hosts it may reach,
 * one directory that outlives it, and an amount of memory. Nothing else of the device is visible to it.
 *
 * ```kotlin
 * val box = NautraBox(context, Image(tar), network = Network.hosts("api.example.com"))
 * val result = box.run(listOf("/bin/hello"))
 * ```
 *
 * Each process runs in a web view that nobody sees, because it brings the compiler the kernel needs.
 * Everything here may be called from any thread.
 *
 * @property memoryMiB the most memory the programs in the box may use between them. It is taken as it is used.
 */
public class NautraBox(
    context: Context,
    public val image: Image,
    environment: Map<String, String> = mapOf("PATH" to "/usr/bin:/bin"),
    public val network: Network = Network.none,
    public val storage: Storage? = null,
    public val memoryMiB: Int = 256,
) {
    public val environment: Map<String, String> = environment.toMap()
    internal val context: Context = context.applicationContext

    /**
     * Starts a program and returns at once. Its input stays open until [Process.closeInput].
     *
     * @param onRefusal called on the main thread when a program reaches for something it was not given.
     * @param onInterruption called on the main thread when the app goes on after the system had stopped it, with how
     * long that was. The program goes on from where it was, but whoever it was talking to may have given up on it.
     */
    public fun start(arguments: List<String>, onRefusal: (Refusal) -> Unit = {}, onInterruption: (Duration) -> Unit = {}): Process {
        require(arguments.isNotEmpty()) { "no program" }
        return Process(this, arguments.toList(), onRefusal, onInterruption)
    }

    /** Runs a program to its end and collects what it wrote. Cancelling ends the program. */
    public suspend fun run(arguments: List<String>, input: ByteArray = ByteArray(0), onRefusal: (Refusal) -> Unit = {}): Result {
        val process = start(arguments, onRefusal)
        try {
            if (input.isNotEmpty()) process.write(input)
            process.closeInput()
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            process.output.collect { (if (it.isError) err else out).write(it.data) }
            return Result(process.exitCode(), out.toByteArray(), err.toByteArray())
        } finally {
            process.terminate()
        }
    }

    public class Result(public val exitCode: Int, public val standardOutput: ByteArray, public val standardError: ByteArray) {
        public val text: String get() = standardOutput.decodeToString()
    }
}

/** The file system a box starts from: uncompressed tar layers, the lowest first. They are read where they are, as needed. */
public class Image(layers: List<File>) {
    public constructor(layer: File) : this(listOf(layer))

    public val layers: List<File> = layers.toList()
}

/** Whom the programs may talk to. Connections are passed on as they are: what is encrypted in the box stays so. */
public class Network(endpoints: Collection<Endpoint>) {
    public val endpoints: Set<Endpoint> = endpoints.toSet()

    /**
     * @property address where the name leads, if not to what the device's own resolver says. Only an address written
     * here, or as the host, may be of this device or of a network that is not public; a name that leads there is refused.
     */
    public class Endpoint(host: String, public val port: Int = 443, public val address: String? = null) {
        public val host: String = host.lowercase()

        init {
            require(host.isNotEmpty()) { "no host" }
            require(port in 1..65535) { "no such port: $port" }
            require(address == null || Addresses.parse(address) != null) { "not an address: $address" }
        }

        override fun equals(other: Any?): Boolean = other is Endpoint && host == other.host && port == other.port && address == other.address
        override fun hashCode(): Int = 31 * host.hashCode() + port
        override fun toString(): String = "$host:$port" + (address?.let { " at $it" } ?: "")
    }

    public companion object {
        public val none: Network = Network(emptyList())
        public fun hosts(vararg names: String, port: Int = 443): Network = Network(names.map { Endpoint(it, port) })
    }
}

/**
 * A directory in the box that is kept in the app's own files. To keep it out of backups, put it under
 * [Context.getNoBackupFilesDir].
 *
 * @property excluding paths under [guestPath] that are never written to the device.
 * @property immediately files handed over as soon as they change, rather than a moment later.
 */
public class Storage(public val directory: File, public val guestPath: String, excluding: List<String> = emptyList(), immediately: List<String> = emptyList()) {
    public val excluding: List<String> = excluding.toList()
    public val immediately: List<String> = immediately.toList()
}

/** A piece of what a program wrote, to its standard output or, if [isError], to its standard error. */
public class Output(public val isError: Boolean, public val data: ByteArray) {
    public val text: String get() = data.decodeToString()
}

/**
 * Something a program tried and was not allowed to do.
 *
 * @property address where the name led, if that is why.
 */
public data class Refusal(val kind: Kind, val host: String, val port: Int, val address: String? = null) {
    public enum class Kind {
        /** No endpoint has this name. */
        NAME,

        /** The name is allowed, at other ports. */
        PORT,

        /** The name is allowed, and leads to this device or to a network that is not public. */
        ADDRESS,

        /** A connection to an address no allowed name stands for. */
        CONNECTION,

        /** A datagram to such an address. */
        DATAGRAM,
    }
}

/** Why a process has no exit code. */
public sealed class NautraException(message: String) : Exception(message) {
    /** A layer of the image is not there, or cannot be read. */
    public class UnreadableLayer(public val layer: File) : NautraException("cannot read $layer")

    /** The device's WebView is missing or lacks what the kernel needs, which came with version 137. */
    public class Unsupported(message: String) : NautraException(message)

    public class Terminated : NautraException("terminated")

    /** The system ended the process, usually for want of memory. */
    public class EndedBySystem : NautraException("ended by the system")

    /** Something could not be kept in the storage. */
    public class StorageFailed(message: String) : NautraException(message)

    public class Failed(message: String) : NautraException(message)
}
