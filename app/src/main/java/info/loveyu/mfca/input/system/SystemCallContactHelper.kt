package info.loveyu.mfca.input.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.pipeline.enrich.IconUploadEnricher
import info.loveyu.mfca.util.LogManager
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal data class CallContactInfo(
    val name: String,
    val avatarUrl: String,
)

/**
 * 按号码查询通讯录联系人名称与头像，并复用现有图片上传配置按 MD5 去重上传。
 */
internal class SystemCallContactHelper(private val context: Context) {

    private val client =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

    private val avatarUrlCache = ConcurrentHashMap<String, String>()

    fun lookup(phone: String): CallContactInfo? {
        if (phone.isBlank() || !hasReadContactsPermission()) return null
        val contact = queryContact(phone) ?: return null
        val avatarUrl = contact.photoUri?.let { resolveAvatarUrl(it, contact.name) }.orEmpty()
        if (contact.name.isEmpty() && avatarUrl.isEmpty()) return null
        return CallContactInfo(name = contact.name, avatarUrl = avatarUrl)
    }

    private fun queryContact(phone: String): RawContact? {
        val uri =
            Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phone),
            )
        return try {
            context.contentResolver
                .query(
                    uri,
                    arrayOf(
                        ContactsContract.PhoneLookup.DISPLAY_NAME,
                        ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
                        ContactsContract.PhoneLookup.PHOTO_URI,
                    ),
                    null,
                    null,
                    null,
                )
                ?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val name = c.getString(0)?.trim().orEmpty()
                    val thumb = c.getString(1)?.trim().orEmpty()
                    val full = c.getString(2)?.trim().orEmpty()
                    val photo = thumb.ifEmpty { full }.takeIf { it.isNotEmpty() }
                    RawContact(name = name, photoUri = photo)
                }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query contact failed: ${e.message}")
            null
        }
    }

    private fun resolveAvatarUrl(photoUriStr: String, contactName: String): String {
        val baseCfg = InputManager.getDefaultIconUploadConfig() ?: return ""
        val cfg = baseCfg.copy(tag = AVATAR_UPLOAD_TAG)
        val bytes = readBytesLimited(Uri.parse(photoUriStr)) ?: return ""
        val md5 = md5Hex(bytes)
        avatarUrlCache[md5]?.let { return it }
        return try {
            val existing = IconUploadEnricher.checkRemote(client, cfg, md5)
            val resolved =
                existing
                    ?: IconUploadEnricher.uploadRemote(
                        client = client,
                        cfg = cfg,
                        bytes = bytes,
                        fileName = "avatar_$md5${fileExtension(bytes)}",
                        description = "${contactName.ifEmpty { "联系人" }}-通话头像",
                    )
            if (!resolved.isNullOrBlank()) {
                if (avatarUrlCache.size >= 500) avatarUrlCache.clear()
                avatarUrlCache[md5] = resolved
                resolved
            } else {
                ""
            }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Upload contact avatar failed for md5=$md5: ${e.message}")
            ""
        }
    }

    private fun readBytesLimited(uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_AVATAR_BYTES) {
                        LogManager.logWarn("SYS_INPUT", "Contact avatar exceeds $MAX_AVATAR_BYTES bytes, skipped")
                        return null
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Read contact avatar failed: ${e.message}")
            null
        }
    }

    private fun hasReadContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fileExtension(bytes: ByteArray): String =
        when (IconUploadEnricher.detectMimeType(bytes)) {
            "image/jpeg" -> ".jpg"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            else -> ".png"
        }

    fun shutdown() {
        runCatching {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private data class RawContact(
        val name: String,
        val photoUri: String?,
    )

    private companion object {
        const val AVATAR_UPLOAD_TAG = "phone-call-avatar"
        const val MAX_AVATAR_BYTES = 512 * 1024
    }
}
