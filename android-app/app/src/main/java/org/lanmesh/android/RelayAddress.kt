package org.lanmesh.android

import java.net.InetAddress
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

internal data class JoinAddress(val addresses: List<String>, val group: UUID? = null, val name: String? = null)

internal fun joinAddress(input: String, port: String): JoinAddress {
    val value = input.trim()
    val code = Regex("""lanmesh:([A-Za-z0-9+/=]+)""", RegexOption.IGNORE_CASE).find(value)
    if (code != null) {
        return try {
            val data = JSONObject(String(Base64.getDecoder().decode(code.groupValues[1]), Charsets.UTF_8))
            val addrs = data.getJSONArray("relay_addrs")
            val candidates = (0 until addrs.length()).mapNotNull {
                runCatching { fullAddress(addrs.getString(it)) }.getOrNull()
            }.distinct()
            require(candidates.isNotEmpty())
            JoinAddress(candidates, UUID.fromString(data.getString("group_id")), data.optString("group_name").ifBlank { null })
        } catch (_: Exception) { throw IllegalArgumentException("分享码无效，请重新复制完整邀请。") }
    }
    val full = value.startsWith('[') && "]:" in value || value.count { it == ':' } == 1
    return JoinAddress(listOf(if (full) fullAddress(value) else relayAddress(value, port)))
}

private fun fullAddress(value: String): String {
    val split = value.lastIndexOf(':')
    require(split > 0) { "请输入含端口的群组地址，例如 192.168.1.8:7000" }
    return relayAddress(value.take(split), value.substring(split + 1))
}

internal fun relayAddress(input: String, port: String): String {
    val host = input.trim().removeSurrounding("[", "]")
    val number = port.trim().toIntOrNull()
    require(number != null && number in 1..65535) { "端口范围为 1–65535" }
    if (':' in host) {
        require(runCatching { InetAddress.getByName(host) }.isSuccess) { "IPv6 地址无效" }
        return "[$host]:$number"
    }
    val parts = host.split('.')
    require(parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.length <= 3 &&
        part.all { it in '0'..'9' } && part.toInt() in 0..255 }) { "请输入有效的中继 IP 地址" }
    return parts.joinToString(".") { it.toInt().toString() } + ":$number"
}
