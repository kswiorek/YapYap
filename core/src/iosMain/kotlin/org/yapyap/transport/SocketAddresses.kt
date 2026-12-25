@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.transport

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

/** The IPv4 or IPv6 address in [address], in network byte order, or null when it holds another kind. */
internal fun ipAddress(address: sockaddr): ByteArray? = when (address.sa_family.toInt()) {
    AF_INET -> address.reinterpret<sockaddr_in>().sin_addr.ptr.reinterpret<UByteVar>()
        .let { raw -> ByteArray(4) { raw[it].toByte() } }

    AF_INET6 -> address.reinterpret<sockaddr_in6>().sin6_addr.ptr.reinterpret<UByteVar>()
        .let { raw -> ByteArray(16) { raw[it].toByte() } }

    else -> null
}
