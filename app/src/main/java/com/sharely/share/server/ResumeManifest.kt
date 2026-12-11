package com.sharely.share.server

import com.sharely.share.data.repository.ResumeFile
import com.sharely.share.data.repository.isSha256
import com.sharely.share.data.repository.resumeIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val FILE_ID_HEADER = "X-File-Id"
internal const val RESUME_OFFSET_HEADER = "X-Resume-Offset"
internal const val UPLOAD_PATH = "/api/upload"
internal const val UPLOAD_CHECKPOINT_PATH = "$UPLOAD_PATH/checkpoint"
internal const val UPLOAD_DISCARD_PATH = "$UPLOAD_PATH/discard"

internal data class ResumeManifest(val files: List<ResumeFile>) {
    val totalBytes = files.sumOf(ResumeFile::size)
    val fingerprint by lazy {
        val fields = files.flatMap { listOf(it.name, it.mimeType, it.size.toString(), it.sha256, it.relativePath.orEmpty()) }
        resumeIdentity(*fields.toTypedArray())
    }

    fun toJson() = buildJsonObject {
        put("files", buildJsonArray {
            for (file in files) addJsonObject {
                put("name", file.name)
                put("mimeType", file.mimeType)
                put("size", file.size)
                put("sha256", file.sha256)
                file.relativePath?.let { put("relativePath", it) }
            }
        })
    }

    companion object {
        const val MAX_JSON_BYTES = 512 * 1024L

        fun parse(json: JsonObject, nearby: Boolean): ResumeManifest? {
            val entries = (json["files"] as? JsonArray)?.takeIf { it.size in 1..MAX_UPLOAD_FILES } ?: return null
            var remaining = MAX_UPLOAD_BYTES
            return ResumeManifest(entries.map { entry ->
                val fields = entry as? JsonObject ?: return null
                fun string(key: String) = (fields[key] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                val name = safeFileName(string("name")?.takeIf { it.length in 1..1024 } ?: return null)
                val mime = if (name.endsWith(".apk", true)) APK_MIME_TYPE else normalizedMimeType(string("mimeType"))
                val size = (fields["size"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
                    ?.takeIf { it in 0..remaining } ?: return null
                val sha256 = string("sha256")?.takeIf(::isSha256) ?: return null
                val path = if (nearby && "relativePath" in fields) safeRelativeDirectory(string("relativePath")) ?: return null else null
                remaining -= size
                ResumeFile(name, mime, size, sha256, path)
            })
        }
    }
}
