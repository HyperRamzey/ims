// SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.Rlog
import android.telephony.TelephonyManager
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_IWLAN
import android.telephony.ims.stub.ImsRegistrationImplBase.REGISTRATION_TECH_LTE
import java.net.Inet6Address
import java.net.InetAddress

internal sealed class ImsNetworkEndpointResolution {
    data class Success(
        val pcscfAddr: InetAddress,
        val localAddr: InetAddress,
    ) : ImsNetworkEndpointResolution()

    object WaitingForPcscf : ImsNetworkEndpointResolution()
    object NoLocalAddress : ImsNetworkEndpointResolution()
}

internal object ImsNetworkState {
    fun registrationTechName(tech: Int): String =
        when (tech) {
            REGISTRATION_TECH_IWLAN -> "IWLAN"
            REGISTRATION_TECH_LTE -> "LTE"
            else -> "unknown($tech)"
        }

    fun detectRegistrationTech(
        connectivityManager: ConnectivityManager,
        network: Network?,
        lp: LinkProperties,
    ): Int {
        val iface = lp.interfaceName ?: ""
        if (iface.startsWith("ipsec", ignoreCase = true)) {
            return REGISTRATION_TECH_IWLAN
        }

        val caps = if (network != null) {
            try {
                connectivityManager.getNetworkCapabilities(network)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            REGISTRATION_TECH_IWLAN
        } else {
            REGISTRATION_TECH_LTE
        }
    }

    fun getPcscfServers(
        lp: LinkProperties,
        ipVersionPolicy: SipIpVersionPolicy = SipIpVersionPolicy.ANY,
    ): List<InetAddress> {
        val addresses = (lp.javaClass.getMethod("getPcscfServers").invoke(lp) as List<*>)
            .filterIsInstance<InetAddress>()
            .sortedBy { if (it is Inet6Address) 0 else 1 }
        val matching = addresses.filter(ipVersionPolicy::accepts)
        return matching.ifEmpty { addresses }
    }

    fun getImsLocalAddress(
        lp: LinkProperties,
        ipVersionPolicy: SipIpVersionPolicy = SipIpVersionPolicy.ANY,
        peerAddress: InetAddress? = null,
    ): InetAddress? {
        val addresses = lp.linkAddresses
            .map { it.address }
            .filter { !it.isAnyLocalAddress && !it.isLoopbackAddress }
            .sortedBy { if (it is Inet6Address) 0 else 1 }
        val sameFamily = peerAddress?.let { peer ->
            addresses.filter { candidate ->
                (candidate is Inet6Address) == (peer is Inet6Address)
            }
        }.orEmpty()
        return sameFamily.firstOrNull(ipVersionPolicy::accepts)
            ?: addresses.firstOrNull(ipVersionPolicy::accepts)
            ?: sameFamily.firstOrNull()
            ?: addresses.firstOrNull()
    }

    fun resolveEndpoint(
        tag: String,
        lp: LinkProperties,
        mnc: String,
        mcc: String,
        preferredPcscf: InetAddress? = null,
        ipVersionPolicy: SipIpVersionPolicy = SipIpVersionPolicy.ANY,
        network: Network? = null,
        isimPcscfsProvider: () -> List<String> = ::emptyList,
    ): ImsNetworkEndpointResolution {
        val pcscfs = getPcscfServers(lp, ipVersionPolicy)
        val pcscf = preferredPcscf ?: if (pcscfs.isNotEmpty()) {
            pcscfs[0]
        } else {
            // RIL did not provide P-CSCF via LinkProperties.
            val dnsFallback = discoverPcscf(
                tag = tag,
                network = network,
                mnc = mnc,
                mcc = mcc,
                isimPcscfs = isimPcscfsProvider(),
                ipVersionPolicy = ipVersionPolicy,
            )

            if (dnsFallback != null) {
                dnsFallback
            } else {
                Rlog.w(tag, "No P-CSCF and all fallbacks failed, waiting for onLinkPropertiesChanged")
                return ImsNetworkEndpointResolution.WaitingForPcscf
            }
        }

        val localAddr = getImsLocalAddress(lp, ipVersionPolicy, pcscf)
        if (localAddr == null) {
            Rlog.w(tag, "No usable local address on IMS link properties")
            return ImsNetworkEndpointResolution.NoLocalAddress
        }

        return ImsNetworkEndpointResolution.Success(pcscf, localAddr)
    }

    /**
     * P-CSCF discovery for when the RIL put none in LinkProperties. Older Samsung RILs
     * (Exynos7885 with a Shannon 327 modem, for one) never fill the data call's P-CSCF
     * list and pass it only to Samsung's own IMS daemon, so we have to find it ourselves:
     *  1. the ISIM's EF P-CSCF records (3GPP TS 31.103 4.2.8), where carriers can provision it
     *  2. the 3GPP IMS domain (TS 23.003 13.2) looked up on the IMS network itself, since its
     *     DNS servers are often only reachable over the IMS APN
     *  3. the same names on the default network, as before
     *  4. persist.ims.pcscf_fallback
     */
    fun discoverPcscf(
        tag: String,
        network: Network?,
        mnc: String,
        mcc: String,
        isimPcscfs: List<String>,
        ipVersionPolicy: SipIpVersionPolicy,
    ): InetAddress? {
        for (raw in isimPcscfs) {
            val host = isimPcscfHost(raw) ?: continue
            val addr = resolveHost(network, host, ipVersionPolicy, allowFamilyFallback = false)
            if (addr != null) {
                Rlog.w(tag, "No P-CSCF from RIL, using the ISIM's $host: $addr")
                return addr
            }
            Rlog.w(tag, "ISIM P-CSCF $host did not resolve")
        }
        if (mnc.isNotEmpty() && mcc.isNotEmpty()) {
            val names = listOf(
                "ims.mnc$mnc.mcc$mcc.3gppnetwork.org",
                "ims.mnc$mnc.mcc$mcc.pub.3gppnetwork.org",
            )
            if (network != null) {
                for (name in names) {
                    val addr = lookup(network, name, ipVersionPolicy, allowFamilyFallback = false) ?: continue
                    Rlog.w(tag, "No P-CSCF from RIL, $name on the IMS network: $addr")
                    return addr
                }
            }
            for (name in names) {
                val addr = lookup(null, name, ipVersionPolicy, allowFamilyFallback = false) ?: continue
                Rlog.w(tag, "No P-CSCF from RIL, $name on the default network: $addr")
                return addr
            }
        }
        val prop = android.os.SystemProperties.get("persist.ims.pcscf_fallback", "")
        if (prop.isNotEmpty()) {
            val addr = resolveHost(network, prop, ipVersionPolicy, allowFamilyFallback = true)
            if (addr != null) {
                Rlog.w(tag, "No P-CSCF from RIL, using persist.ims.pcscf_fallback: $addr")
                return addr
            }
        }
        return null
    }

    /**
     * An ISIM P-CSCF record is "<address type><address>" (00 FQDN, 01 IPv4, 02 IPv6) and
     * reaches us as text, so only textual addresses are usable; anything else is skipped.
     * Raw 4-byte binary IPv4 (type 01) or 16-byte binary IPv6 (type 02) records whose octets
     * happen to be printable ASCII are rejected by requiring '.' / ':' respectively.
     */
    fun isimPcscfHost(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val type = raw[0].code
        val body = if (type in 0..2) raw.substring(1) else raw
        val host = body.trim()
        if (host.isEmpty() || !host.all { c -> c.code in 0x21..0x7e }) return null
        if (type == 1 && !host.contains('.')) return null
        if (type == 2 && !host.contains(':')) return null
        return host
    }

    private fun resolveHost(
        network: Network?,
        host: String,
        ipVersionPolicy: SipIpVersionPolicy,
        allowFamilyFallback: Boolean,
    ): InetAddress? =
        if (network != null) {
            lookup(network, host, ipVersionPolicy, allowFamilyFallback)
                ?: lookup(null, host, ipVersionPolicy, allowFamilyFallback)
        } else {
            lookup(null, host, ipVersionPolicy, allowFamilyFallback)
        }

    private fun lookup(
        network: Network?,
        host: String,
        ipVersionPolicy: SipIpVersionPolicy,
        allowFamilyFallback: Boolean,
    ): InetAddress? =
        try {
            val all = (if (network != null) network.getAllByName(host) else InetAddress.getAllByName(host))
                .sortedBy { if (it is Inet6Address) 0 else 1 }
            all.firstOrNull(ipVersionPolicy::accepts)
                ?: if (allowFamilyFallback) all.firstOrNull() else null
        } catch (t: Throwable) {
            null
        }

    fun ratName(rat: Int): String =
        when (rat) {
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
            TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> "UNKNOWN"
            else -> "rat($rat)"
        }

    fun isRatReadyForImsNetworkRequest(
        tag: String,
        telephonyManager: TelephonyManager,
    ): Boolean {
        val dataRat = try {
            telephonyManager.dataNetworkType
        } catch (t: Throwable) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }

        val voiceRat = try {
            telephonyManager.voiceNetworkType
        } catch (t: Throwable) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }

        val ready =
            dataRat == TelephonyManager.NETWORK_TYPE_LTE ||
                dataRat == TelephonyManager.NETWORK_TYPE_NR ||
                dataRat == TelephonyManager.NETWORK_TYPE_IWLAN ||
                voiceRat == TelephonyManager.NETWORK_TYPE_LTE ||
                voiceRat == TelephonyManager.NETWORK_TYPE_NR

        Rlog.d(
            tag,
            "IMS network request RAT gate: data=${ratName(dataRat)} voice=${ratName(voiceRat)} ready=$ready",
        )

        return ready
    }
}
