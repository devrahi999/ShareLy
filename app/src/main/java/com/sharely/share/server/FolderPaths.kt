package com.sharely.share.server

import kotlin.io.encoding.Base64

// Leave room for the rest of a transfer header and for the receiving filesystem's root path.
internal const val MAX_RELATIVE_PATH_BYTES = 2 * 1024
internal const val RELATIVE_PATH_HEADER = "X-ShareLy-Folder"

internal fun safeFolderSegment(raw: String): String = safeFileName(raw.replace('/', '_').replace('\\', '_'), "Folder")

internal fun safeRelativeDirectory(raw: String?): String? {
    if (raw.isNullOrBlank() || raw.length > MAX_RELATIVE_PATH_BYTES) return null
    val path = raw.split('/', '\\').asSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && it != "." && it != ".." }
        .map(::safeFolderSegment)
        .joinToString("/")
    return path.takeIf { it.isNotEmpty() && it.encodeToByteArray().size <= MAX_RELATIVE_PATH_BYTES }
}

internal fun encodeFolderHeader(path: String): String = Base64.UrlSafe.encode(path.encodeToByteArray())

internal fun decodeFolderHeader(header: String): String? {
    require(header.length in 1..((MAX_RELATIVE_PATH_BYTES + 2) / 3 * 4))
    val bytes = Base64.UrlSafe.decode(header)
    require(bytes.size <= MAX_RELATIVE_PATH_BYTES)
    return safeRelativeDirectory(bytes.decodeToString(throwOnInvalidSequence = true))
}
