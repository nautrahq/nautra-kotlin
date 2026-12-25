// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import android.net.InetAddresses
import java.net.InetAddress

/**
 * Where an allowed name may lead. A name is somebody else's to point, so it is held to the public internet: it leads
 * neither to this device nor to the network around it, unless the app wrote the address itself.
 */
internal object Addresses {
    /** The same list as NOT_PUBLIC in Nautra's src/grants.almd. */
    private val notPublic = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24",
        "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
        "::/3", "4000::/2", "8000::/1", "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20",
    ).map { range -> range.split('/').let { (net, bits) -> InetAddresses.parseNumericAddress(net).address to bits.toInt() } }

    /**
     * 64:ff9b::/96. On a mobile network of IPv6 alone (NAT64) every IPv4 host has an address in it, which ends with its
     * own. Nautra refuses these whole; a phone that did would reach little there, so here the IPv4 address decides.
     */
    private val translated = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

    fun isPublic(address: InetAddress): Boolean = isPublic(address.address)

    private fun isPublic(a: ByteArray): Boolean {
        if (a.size == 16 && a.copyOf(12).contentEquals(translated)) return isPublic(a.copyOfRange(12, 16))
        return notPublic.none { (net, bits) ->
            net.size == a.size && (0 until bits).all { ((net[it / 8].toInt() xor a[it / 8].toInt()) and (0x80 shr (it % 8))) == 0 }
        }
    }

    /** An address as it is written, or null for a name. */
    fun parse(text: String): InetAddress? = if (InetAddresses.isNumericAddress(text)) InetAddresses.parseNumericAddress(text) else null
}
