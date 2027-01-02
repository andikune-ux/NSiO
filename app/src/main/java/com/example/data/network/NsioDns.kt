package com.example.data.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * DNS-over-HTTPS resolver shared by playlist discovery and native media playback.
 * DoH is attempted first; Android's configured resolver remains the compatibility fallback.
 */
internal object NsioDns {
    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private val resolvers = listOf(
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.google/dns-query".toHttpUrlCompat())
            .bootstrapDnsHosts(
                listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4"))
            )
            .build(),
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrlCompat())
            .bootstrapDnsHosts(
                listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
            )
            .build()
    )

    val resolver: Dns = Dns { hostname ->
        var lastError: Throwable? = null
        for (candidate in resolvers) {
            try {
                val addresses = candidate.lookup(hostname)
                if (addresses.isNotEmpty()) return@Dns addresses
            } catch (error: Exception) {
                lastError = error
            }
        }
        try {
            Dns.SYSTEM.lookup(hostname)
        } catch (systemError: Exception) {
            lastError?.let(systemError::addSuppressed)
            throw systemError
        }
    }
}

private fun String.toHttpUrlCompat() = okhttp3.HttpUrl.Companion.toHttpUrl(this)
