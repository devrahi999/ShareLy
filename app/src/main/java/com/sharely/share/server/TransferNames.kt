package com.sharely.share.server

import java.text.Normalizer
import java.util.Locale

private const val FILENAME_BYTES = 200
private const val HEX = "0123456789ABCDEF"
private val windowsDevice = Regex("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]", RegexOption.IGNORE_CASE)
private val mimePattern = Regex("[a-zA-Z0-9!#$&^_.+\\-]+/[a-zA-Z0-9!#$&^_.+\\-]+")
internal const val BINARY_MIME_TYPE = "application/octet-stream"
internal const val APK_MIME_TYPE = "application/vnd.android.package-archive"

internal fun safeFileName(raw: String, fallback: String = "file"): String {
    val leaf = raw.substringAfterLast('/').substringAfterLast('\\').take(1024)
    val clean = Normalizer.normalize(leaf, Normalizer.Form.NFC).map { ch ->
        when {
            ch.isISOControl() || ch in ":*?\"<>|" || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' -> '_'
            else -> ch
        }
    }.joinToString("").trim { it.isWhitespace() || it == '.' }.ifEmpty { fallback }
    val name = if (windowsDevice.matches(clean.substringBefore('.').trimEnd())) "_$clean" else clean
    val (stem, extension) = splitFileName(name)
    val maxStemBytes = FILENAME_BYTES - extension.encodeToByteArray().size
    return stem.takeUtf8Bytes(maxStemBytes).trimEnd { it.isWhitespace() || it == '.' } + extension
}

internal fun numberedFileName(name: String, number: Int): String = fileNameWithSuffix(name, number.toString())

internal fun fileNameWithSuffix(name: String, suffix: String): String {
    val (stem, extension) = splitFileName(name)
    return "$stem ($suffix)$extension"
}

internal fun installedApkFileName(label: String, version: String, isSplit: Boolean): String {
    // Keep both components, replacing separators instead of interpreting them as directories.
    fun component(raw: String, fallback: String) = safeFileName(raw.replace('/', '_').replace('\\', '_'), fallback)
    val safeVersion = component(version, "unknown").takeUtf8Bytes(48).trimEnd { it.isWhitespace() || it == '.' }
    val suffix = "_v$safeVersion.${if (isSplit) "apks" else "apk"}"
    val stem = component(label, "App").takeUtf8Bytes(FILENAME_BYTES - suffix.encodeToByteArray().size)
        .trimEnd { it.isWhitespace() || it == '.' }
    return stem + suffix
}

private fun splitFileName(name: String): Pair<String, String> {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return name to ""
    val extension = name.substring(dot)
    return if (extension.encodeToByteArray().size <= 32) name.substring(0, dot) to extension else name to ""
}

private fun String.takeUtf8Bytes(limit: Int): String {
    var offset = 0
    var remaining = limit
    while (offset < length) {
        val codePoint = codePointAt(offset)
        remaining -= when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
        if (remaining < 0) break
        offset += Character.charCount(codePoint)
    }
    return substring(0, offset)
}

internal fun normalizedMimeType(raw: String?): String = raw?.substringBefore(';')?.trim()
    ?.takeIf { it.length <= 120 && mimePattern.matches(it) }?.lowercase(Locale.ROOT) ?: BINARY_MIME_TYPE

internal fun attachmentDisposition(rawName: String, inline: Boolean = false): String {
    val name = safeFileName(rawName)
    // Older Safari uses the quoted ASCII fallback. Never put percent escapes in that field.
    val fallback = Normalizer.normalize(name, Normalizer.Form.NFKD)
        .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        .map { if (it in ' '..'~' && it !in "%\"\\/<>:*?|") it else '_' }.joinToString("")
    val encoded = buildString {
        for (byte in name.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
                append(char)
            } else {
                append('%').append(HEX[value shr 4]).append(HEX[value and 0xF])
            }
        }
    }
    val disposition = if (inline) "inline" else "attachment"
    return "$disposition; filename=\"$fallback\"; filename*=UTF-8''$encoded"
}
