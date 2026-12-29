package moe.n4tsu.ash

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import droidmony.Settings
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/** Wireless debugging (hdcd over TCP) inside a container. */
object Hdc {
    const val DEFAULT_PORT = 8710
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    enum class Outcome { OK, NEED_RESTART, FAILED }
    data class Answer(val outcome: Outcome, val detail: String = "")
    data class LiveState(val mode: String?, val port: Int?, val dev: Boolean?, val running: Boolean)

    @JvmStatic fun port(s: Settings): Int = s[Settings.HDC_PORT].toIntOrNull()?.takeIf { it in MIN_PORT..MAX_PORT } ?: DEFAULT_PORT
    fun validPort(v: String): Boolean = v.isBlank() || v.trim().toIntOrNull()?.let { it in MIN_PORT..MAX_PORT } == true

    /** Reads the live wireless-debugging state from a running container in a single shell call. */
    fun read(c: Context, id: String): LiveState? {
        val r = Store.shell(
            c,
            id,
            "echo mode=${'$'}(param get persist.hdc.mode.tcp); echo port=${'$'}(param get persist.hdc.port); echo dev=${'$'}(param get const.security.developermode.state)",
            8,
        )
        if (r.code != 0 && r.text.isBlank()) return null
        var mode: String? = null
        var port: Int? = null
        var dev: Boolean? = null
        for (line in r.text.lines()) {
            val k = line.substringBefore('=', "")
            val v = line.substringAfter('=', "").trim()
            when (k) {
                "mode" -> if (v == "enable" || v == "disable") mode = v
                "port" -> port = v.toIntOrNull()?.takeIf { it in MIN_PORT..MAX_PORT }
                "dev" -> if (v == "true" || v == "false") dev = v == "true"
            }
        }
        return LiveState(mode, port, dev, running(id))
    }

    fun devFile(c: Context, id: String) = File(Store.root(c, id), ".fake/proc/dsmm/developer")
    @JvmStatic fun devOn(c: Context, id: String) = "=true" in Store.read(devFile(c, id))
    @JvmStatic fun enableDev(c: Context, id: String) {
        val f = devFile(c, id)
        f.parentFile?.mkdirs()
        Store.write(f, "const.security.developermode.state=true\n")
    }

    /** True while an hdcd process belonging to container `id` is alive. */
    fun running(id: String): Boolean {
        val suffix = "/$id/root"
        for (p in File("/proc").list() ?: return false) {
            if (!p[0].isDigit()) continue
            val w = try { File("/proc/$p/cmdline").readText() } catch (_: Exception) { continue }
            if (!w.startsWith("msh\u0000")) continue
            val parts = w.split('\u0000')
            if (parts.getOrNull(1)?.endsWith(suffix) == true && parts.getOrNull(2)?.endsWith("/hdcd") == true) return true
        }
        return false
    }

    /** Best IPv4 address for connecting to hdcd (prefers active Wi-Fi/LAN, then hotspot/USB-tether/LAN interfaces, never cellular/VPN). */
    fun address(c: Context, id: String): String {
        try {
            val cm = c.getSystemService(ConnectivityManager::class.java)
            val n = cm?.activeNetwork
            val caps = n?.let { cm.getNetworkCapabilities(it) }
            val lp = n?.let { cm.getLinkProperties(it) }
            if (lp != null && caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                lp.linkAddresses.mapNotNull { it.address as? Inet4Address }
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?.hostAddress?.let { return it }
            }
        } catch (_: Exception) { }
        try {
            val lanPrefixes = listOf("wlan", "swlan", "ap", "softap", "eth", "rndis", "usb", "ncm")
            val skipPrefixes = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "dummy", "v4-")
            var fallback: String? = null
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (skipPrefixes.any { name.startsWith(it) }) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress && a.isSiteLocalAddress) {
                        val ip = a.hostAddress ?: continue
                        if (lanPrefixes.any { name.startsWith(it) }) return ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            if (fallback != null) return fallback
        } catch (_: Exception) { }
        val parts = Store.read(File(Store.folder(c, id), "run/net")).trim().split(' ')
        if (parts.size >= 5 && parts[4] in listOf("1", "2")) {
            parts[0].toLongOrNull()?.let { num ->
                val ip = (0..3).joinToString(".") { "${(num shr (8 * it)) and 255}" }
                if (ip != "192.0.0.2" && ip != "0.0.0.0") return ip
            }
        }
        return "127.0.0.1"
    }

    /** Turns hdcd TCP mode on or off inside a running container. */
    @JvmStatic fun apply(c: Context, id: String, on: Boolean, port: Int = DEFAULT_PORT): Answer {
        val safePort = if (port in MIN_PORT..MAX_PORT) port else DEFAULT_PORT
        return if (on) {
            val dev = Store.shell(c, id, "param get const.security.developermode.state", 8)
            if (dev.text.trim() != "true") {
                enableDev(c, id)
                return Answer(Outcome.NEED_RESTART, dev.text)
            }
            val cmd = "param set persist.hdc.port $safePort && param set persist.hdc.mode.usb disable && param set persist.hdc.mode.tcp disable && param set persist.hdc.mode.tcp enable"
            val r = Store.shell(c, id, cmd, 12)
            if (r.code != 0) return Answer(Outcome.FAILED, r.text)
            for (i in 0 until 8) {
                if (running(id)) return Answer(Outcome.OK, "running")
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            }
            Answer(Outcome.OK, r.text)
        } else {
            val r = Store.shell(c, id, "param set persist.hdc.mode.usb disable; param set persist.hdc.mode.tcp disable", 10)
            if (r.code == 0) Answer(Outcome.OK, r.text) else Answer(Outcome.FAILED, r.text)
        }
    }
}
