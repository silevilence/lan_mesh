package org.lanmesh.android

internal data class NicknameProfile(val name: String?, val choices: List<String> = emptyList())

internal fun nicknameProfile(saved: String?, previous: List<String>, default: String): NicknameProfile {
    if (saved != null) return NicknameProfile(saved)
    val names = previous.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return when (names.size) {
        0 -> NicknameProfile(default.ifBlank { "Android" })
        1 -> NicknameProfile(names.single())
        else -> NicknameProfile(null, names)
    }
}
