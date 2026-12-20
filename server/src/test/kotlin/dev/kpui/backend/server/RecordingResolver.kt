package dev.kpui.backend.server

import java.net.InetAddress
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolverProvider
import java.util.Collections
import java.util.stream.Stream

/**
 * Replaces the JVM's name resolution in the server's tests (registered in
 * `META-INF/services`) and records every name looked up. A connection to another host starts
 * with looking up its name, so [OutgoingConnectionsTest] can see whether the server tried one.
 */
class RecordingResolverProvider : InetAddressResolverProvider() {
    override fun get(configuration: Configuration): InetAddressResolver {
        val builtin = configuration.builtinResolver()
        return object : InetAddressResolver {
            override fun lookupByName(host: String, lookupPolicy: InetAddressResolver.LookupPolicy): Stream<InetAddress> {
                lookups += host
                return builtin.lookupByName(host, lookupPolicy)
            }

            override fun lookupByAddress(addr: ByteArray): String = builtin.lookupByAddress(addr)
        }
    }

    override fun name(): String = "kpui-recording"

    companion object {
        /** Every name the test JVM has looked up so far. */
        val lookups: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    }
}
