package com.mtcproxy.app

/**
 * 1-Click Parser for ProxyPorts CLI commands & universal proxy strings:
 *  - $ curl -v -x http://user:pass@82.29.113.47:48697 https://ipv4.icanhazip.com
 *  - curl -x socks5://user:pass@ip:port ...
 *  - http://user:pass@ip:port  |  socks5://user:pass@ip:port
 *  - user:pass@ip:port  |  ip:port:user:pass  |  ip:port
 */
object CliProxyParser {

    private val vlessRegex = Regex(
        """(?i)(?:mtc-cf|vless)://([^@\s]+)@([A-Za-z0-9.\-]+):(\d{1,5})(?:\?[^#\s]*)?(?:#([^\s]+))?"""
    )
    private val urlRegex = Regex(
        """(?i)(socks5h?|https?)://(?:([^:@\s]+):([^@\s]+)@)?([A-Za-z0-9.\-]+):(\d{1,5})"""
    )
    private val userAtHostRegex = Regex(
        """^([^:@\s]+):([^@\s]+)@([A-Za-z0-9.\-]+):(\d{1,5})$"""
    )
    private val ipPortUserPassRegex = Regex(
        """^([A-Za-z0-9.\-]+):(\d{1,5}):([^:\s]+):([^\s]+)$"""
    )
    private val ipPortOnlyRegex = Regex(
        """^([A-Za-z0-9.\-]+):(\d{1,5})$"""
    )

    fun parseAll(rawInput: String): List<ProxyServer> {
        val results = mutableListOf<ProxyServer>()
        val cleanedWhole = rawInput
            .replace("\r\n", "\n")
            .replace("\\\n", " ")
            .trim()

        val vlessMatches = vlessRegex.findAll(cleanedWhole).toList()
        if (vlessMatches.isNotEmpty()) {
            for (m in vlessMatches) {
                val uuid = m.groupValues[1].lowercase()
                val host = m.groupValues[2]
                val port = m.groupValues[3].toIntOrNull() ?: 443
                val tag = m.groupValues[4].ifBlank { "CF Relay $host" }
                results.add(
                    ProxyServer(
                        name = tag,
                        host = host,
                        port = port,
                        username = uuid,
                        password = "",
                        protocol = ProxyProtocol.CF_WSS
                    )
                )
            }
            return results
        }

        val urlMatches = urlRegex.findAll(cleanedWhole).toList()
        if (urlMatches.isNotEmpty()) {
            for (m in urlMatches) {
                val scheme = m.groupValues[1].lowercase()
                val user = m.groupValues[2]
                val pass = m.groupValues[3]
                val host = m.groupValues[4]
                val port = m.groupValues[5].toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                val proto = if (scheme.startsWith("socks5")) ProxyProtocol.SOCKS5 else ProxyProtocol.AUTO
                results.add(
                    ProxyServer(
                        name = "ProxyPorts $host",
                        host = host,
                        port = port,
                        username = user,
                        password = pass,
                        protocol = proto
                    )
                )
            }
            return results
        }

        cleanedWhole.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            parseSingleLine(line)?.let { results.add(it) }
        }
        return results
    }

    private fun parseSingleLine(line: String): ProxyServer? {
        userAtHostRegex.matchEntire(line)?.let { m ->
            val port = m.groupValues[4].toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return ProxyServer(
                name = "ProxyPorts ${m.groupValues[3]}",
                host = m.groupValues[3],
                port = port,
                username = m.groupValues[1],
                password = m.groupValues[2],
                protocol = ProxyProtocol.AUTO
            )
        }
        ipPortUserPassRegex.matchEntire(line)?.let { m ->
            val port = m.groupValues[2].toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return ProxyServer(
                name = "ProxyPorts ${m.groupValues[1]}",
                host = m.groupValues[1],
                port = port,
                username = m.groupValues[3],
                password = m.groupValues[4],
                protocol = ProxyProtocol.AUTO
            )
        }
        ipPortOnlyRegex.matchEntire(line)?.let { m ->
            val port = m.groupValues[2].toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return ProxyServer(
                name = "ProxyPorts ${m.groupValues[1]}",
                host = m.groupValues[1],
                port = port,
                protocol = ProxyProtocol.AUTO
            )
        }
        return null
    }
}
