package cn.tingmo.app

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import okhttp3.*

// Track the connection phase per call. A failed response or a partially sent POST
// must never be replayed by the TLS fallback.
internal class SourceHandshake : EventListener() {
    private var handshaking = false
    private var sent = false
    var address: InetAddress? = null
        private set

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        handshaking = false
        address = inetSocketAddress.address
    }

    override fun secureConnectStart(call: Call) {
        handshaking = true
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        handshaking = false
    }

    override fun requestHeadersStart(call: Call) {
        sent = true
    }

    fun mayRetry(error: IOException): Boolean {
        if (!handshaking || sent) return false
        val causes = error.networkCauses()
        if (causes.any { it.isTrustFailure() || it is SocketTimeoutException }) return false
        return causes.any {
            it is EOFException ||
                it is SocketException ||
                it is SSLProtocolException ||
                it is SSLException &&
                    listOf("protocol_version", "protocol version", "connection closed",
                        "handshake_failure", "no_application_protocol").any { marker ->
                        it.message.orEmpty().contains(marker, ignoreCase = true)
                    }
        }
    }
}

private fun Throwable.networkCauses() = generateSequence(this) { it.cause }.take(10)

private fun Throwable.isTrustFailure() =
    this is SSLPeerUnverifiedException ||
        this is CertificateException ||
        this is CertPathValidatorException ||
        this is SSLException && message.orEmpty().contains("cert", ignoreCase = true)

internal fun sourceTransportMessage(error: IOException): String {
    val causes = error.networkCauses()
    return when {
        causes.any { it is UnknownHostException } -> "域名不可用或指向非公网地址"
        causes.any { it is SSLPeerUnverifiedException } -> "无法核实站点身份，请检查证书与域名是否匹配"
        causes.any { it is CertificateExpiredException } -> "站点证书已过期，请检查系统时间或更换书源"
        causes.any { it is CertificateNotYetValidException } -> "站点证书尚未生效，请检查系统时间"
        causes.any { it.isTrustFailure() } -> "无法验证站点证书链，请更换书源或稍后再试"
        causes.any { it is SocketTimeoutException } -> "站点连接或读取超时，请稍后重试"
        causes.any { it is SSLException } -> "TLS 握手失败，站点中断连接或协议不兼容"
        else -> "无法读取页面，请检查网络及站点状态"
    }
}

// Keep the platform trust manager, hostname verification and public DNS filter.
// Use a second modern TLS profile for peers that close during protocol negotiation.
internal fun OkHttpClient.sourceCompatibilityClient(failedAddress: InetAddress?): OkHttpClient {
    val verifiedDns = dns
    val compatible = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .tlsVersions(TlsVersion.TLS_1_2)
        .build()
    return newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionSpecs(listOf(compatible))
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                verifiedDns.lookup(hostname).sortedBy { it == failedAddress }
        })
        .build()
}
