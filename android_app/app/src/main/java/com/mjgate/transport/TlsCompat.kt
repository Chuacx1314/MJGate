package com.mjgate.transport

import android.content.Context
import android.os.Build
import com.mjgate.R
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Provides OkHttpClients trusting BOTH system CAs and the bundled 6-root CA bundle
 * (ISRG Root X1/X2, GTS Root R1/R4, SSL.com ECC/RSA) with explicit TLS 1.2 enablement
 * on Android 6.0.1–9 (API 23–28) so Cloudflare Universal SSL / Let's Encrypt HTTPS
 * tunnels connect reliably even on older car head units.
 */
object TlsCompat {
    private fun loadBundledCertificates(context: Context): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        return context.resources.openRawResource(R.raw.remote_ca_bundle).use { stream ->
            cf.generateCertificates(stream).filterIsInstance<X509Certificate>()
        }
    }

    private fun loadBundledTrustManager(context: Context): X509TrustManager {
        val certs = loadBundledCertificates(context)
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            certs.forEachIndexed { idx, cert ->
                setCertificateEntry("ca_$idx", cert)
            }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun loadSystemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun compositeTrustManager(context: Context): X509TrustManager {
        val systemTm = loadSystemTrustManager()
        val bundledTm = loadBundledTrustManager(context)
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                systemTm.checkClientTrusted(chain, authType)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                try {
                    systemTm.checkServerTrusted(chain, authType)
                } catch (_: CertificateException) {
                    bundledTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                systemTm.acceptedIssuers + bundledTm.acceptedIssuers
        }
    }

    fun bundledCertCount(context: Context): Int = try {
        loadBundledCertificates(context).size
    } catch (_: Exception) {
        0
    }

    fun isBundledCertReadable(context: Context): Boolean = bundledCertCount(context) >= 6

    /**
     * IPv4-first DNS resolver to prevent Cloudflare / dual-stack tunnels from stalling
     * on unroutable IPv6 addresses (e.g. 3500ms connect timeout on car head units),
     * while preserving IPv6 untouched on IPv6-only / NAT64 networks.
     */
    object Ipv4FirstDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            sortAddresses(Dns.SYSTEM.lookup(hostname))

        fun sortAddresses(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val v4 = ArrayList<InetAddress>(addresses.size)
            val v6 = ArrayList<InetAddress>(addresses.size)
            for (addr in addresses) {
                if (addr is Inet4Address) v4.add(addr) else v6.add(addr)
            }
            if (v4.isEmpty() || v6.isEmpty()) return addresses
            v4.addAll(v6)
            return v4
        }
    }

    fun createClient(
        context: Context,
        probeOnly: Boolean = false,
        ota: Boolean = false
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .dns(Ipv4FirstDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)

        when {
            ota -> {
                builder.connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(120, TimeUnit.SECONDS)
                    .writeTimeout(120, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.SECONDS)
            }
            probeOnly -> {
                builder.connectTimeout(2500, TimeUnit.MILLISECONDS)
                    .readTimeout(2500, TimeUnit.MILLISECONDS)
                    .writeTimeout(2500, TimeUnit.MILLISECONDS)
                    .callTimeout(3000, TimeUnit.MILLISECONDS)
            }
            else -> {
                builder.connectTimeout(3500, TimeUnit.MILLISECONDS)
                    .readTimeout(5500, TimeUnit.MILLISECONDS)
                    .writeTimeout(5500, TimeUnit.MILLISECONDS)
                    .callTimeout(7500, TimeUnit.MILLISECONDS)
            }
        }

        try {
            val tm = compositeTrustManager(context)
            val sslContext = SSLContext.getInstance("TLSv1.2")
            sslContext.init(null, arrayOf(tm), null)
            val sf: SSLSocketFactory = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Tls12SocketFactory(sslContext.socketFactory)
            } else {
                sslContext.socketFactory
            }
            builder.sslSocketFactory(sf, tm)
            val spec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
                .build()
            builder.connectionSpecs(listOf(spec, ConnectionSpec.CLEARTEXT))
        } catch (_: Exception) {
            // Fall back to default OkHttp TLS setup if platform provider behaves unexpectedly
        }
        return builder.build()
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                try {
                    socket.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.3")
                        .filter { it in socket.supportedProtocols }
                        .toTypedArray()
                } catch (_: Exception) {
                    socket.enabledProtocols = arrayOf("TLSv1.2")
                }
            }
            return socket
        }
    }
}
