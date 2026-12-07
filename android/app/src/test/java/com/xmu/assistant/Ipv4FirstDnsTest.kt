package com.xmu.assistant

import java.net.InetAddress
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Test

class Ipv4FirstDnsTest {
    private val v4a = InetAddress.getByName("192.0.2.1")
    private val v4b = InetAddress.getByName("192.0.2.2")
    private val v6a = InetAddress.getByName("2001:db8::1")
    private val v6b = InetAddress.getByName("2001:db8::2")

    @Test
    fun `XMU hosts put IPv4 first without losing addresses or stable order`() {
        val dns = Ipv4FirstDns(dnsReturning(v6a, v4a, v6b, v4b))

        assertEquals(listOf(v4a, v4b, v6a, v6b), dns.lookup("ids.xmu.edu.cn"))
    }

    @Test
    fun `non-XMU hosts preserve system address order`() {
        val dns = Ipv4FirstDns(dnsReturning(v6a, v4a, v6b, v4b))

        assertEquals(listOf(v6a, v4a, v6b, v4b), dns.lookup("smtp.qq.com"))
    }

    @Test
    fun `IPv6-only results remain available`() {
        val dns = Ipv4FirstDns(dnsReturning(v6a, v6b))

        assertEquals(listOf(v6a, v6b), dns.lookup("ids.xmu.edu.cn"))
    }

    @Test
    fun `IPv4-only results remain unchanged`() {
        val dns = Ipv4FirstDns(dnsReturning(v4a, v4b))

        assertEquals(listOf(v4a, v4b), dns.lookup("ids.xmu.edu.cn"))
    }

    @Test
    fun `strict mode removes unusable IPv6 when IPv4 is available`() {
        val dns = Ipv4FirstDns(
            delegate = dnsReturning(v6a, v4a, v6b, v4b),
            ipv4OnlyWhenAvailable = true,
        )

        assertEquals(listOf(v4a, v4b), dns.lookup("ids.xmu.edu.cn"))
    }

    @Test
    fun `strict mode keeps IPv6 for IPv6-only hosts`() {
        val dns = Ipv4FirstDns(
            delegate = dnsReturning(v6a, v6b),
            ipv4OnlyWhenAvailable = true,
        )

        assertEquals(listOf(v6a, v6b), dns.lookup("ids.xmu.edu.cn"))
    }

    @Test
    fun `caching dns reuses resolved addresses until ttl expires or invalidated`() {
        var now = 1_000L
        var lookups = 0
        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups += 1
                return listOf(if (lookups == 1) v4a else v4b)
            }
        }
        val dns = CachingDns(delegate = delegate, ttlMillis = 5_000L, nowMillis = { now })

        assertEquals(listOf(v4a), dns.lookup("lnt.xmu.edu.cn"))
        now += 1_000L
        assertEquals(listOf(v4a), dns.lookup("lnt.xmu.edu.cn"))
        assertEquals(1, lookups)

        // 过期后重新解析
        now += 5_000L
        assertEquals(listOf(v4b), dns.lookup("lnt.xmu.edu.cn"))
        assertEquals(2, lookups)

        // 显式失效/清空后重新解析
        dns.invalidate("lnt.xmu.edu.cn")
        assertEquals(listOf(v4b), dns.lookup("lnt.xmu.edu.cn"))
        assertEquals(3, lookups)
        dns.clear()
        assertEquals(listOf(v4b), dns.lookup("lnt.xmu.edu.cn"))
        assertEquals(4, lookups)
    }

    private fun dnsReturning(vararg addresses: InetAddress): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = addresses.toList()
    }
}
