package io.github.hsd221.phonebridge

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

/** 只从本机授权树逐级查找子项。远端不能提供 URI 或文档 ID。 */
internal class PhoneFiles(private val resolver: ContentResolver, private val prefs: BridgePrefs, private val ensure: () -> Unit) {
    private data class Entry(val uri: Uri, val name: String, val mime: String, val size: Long?) {
        val directory get() = mime == Document.MIME_TYPE_DIR
    }

    private fun unavailable(): Nothing = throw ToolFailure("FILE_UNAVAILABLE", text(R.string.err_file_unavailable))
    private fun missing(): Nothing = throw ToolFailure("FILE_NOT_FOUND", text(R.string.err_file_not_found))
    private fun exists(): Nothing = throw ToolFailure("FILE_EXISTS", text(R.string.err_file_exists))
    private fun noFolder(): Nothing = throw ToolFailure("FILE_FOLDER_REQUIRED", text(R.string.err_transfer_folder))

    private inline fun <T> access(action: (Uri) -> T): T {
        ensure()
        val tree = prefs.transferTree ?: noFolder()
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission }) noFolder()
        return try {
            action(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
        } catch (_: SecurityException) { noFolder() }
        catch (_: FileNotFoundException) { missing() }
        catch (_: IOException) { unavailable() }
    }

    private fun children(parent: Uri, visit: (Entry) -> Boolean) {
        ensure()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val cursor = resolver.query(uri, columns, null, null, null) ?: unavailable()
        cursor.use {
            while (it.moveToNext()) {
                ensure()
                val name = it.getString(1) ?: continue
                if (!validFileName(name)) continue
                val child = DocumentsContract.buildDocumentUriUsingTree(parent, it.getString(0))
                val size = if (it.isNull(3)) null else it.getLong(3).takeIf { n -> n >= 0 }
                if (!visit(Entry(child, name, it.getString(2).orEmpty(), size))) break
            }
        }
    }

    private fun find(parent: Uri, name: String): Entry? {
        var found: Entry? = null
        children(parent) {
            if (it.name == name) {
                if (found != null) unavailable() // 名称不唯一时不能猜测要读的文件。
                found = it
            }
            true
        }
        return found
    }

    private fun directory(root: Uri, parts: List<String>) = parts.fold(root) { parent, name ->
        find(parent, name)?.takeIf { it.directory }?.uri ?: missing()
    }

    fun list(args: JSONObject): JSONObject {
        if (args.getString("side") == "bridge") return JSONObject()
        return access { root ->
            val path = args.optString("path")
            val parent = if (path.isEmpty()) root else directory(root, path.split('/'))
            val offset = args.optInt("offset", 0)
            val limit = args.optInt("limit", 50)
            val entries = JSONArray()
            var count = 0
            var more = false
            children(parent) { entry ->
                if (count++ < offset) return@children true
                if (entries.length() >= limit) { more = true; return@children false }
                entries.put(JSONObject().put("name", entry.name).put("type", if (entry.directory) "directory" else "file")
                    .put("sizeBytes", if (entry.directory) JSONObject.NULL else entry.size ?: JSONObject.NULL))
                true
            }
            JSONObject().put("side", "phone").put("path", path).put("entries", entries)
                .put("nextOffset", if (more) offset + limit else JSONObject.NULL)
        }
    }

    suspend fun transfer(args: JSONObject, exchange: FileExchange): JSONObject = access { root ->
        val parts = args.getString("phonePath").split('/')
        val parent = directory(root, parts.dropLast(1))
        val name = parts.last()
        val entry = find(parent, name)
        val thumbnail = if (args.getString("direction") == "phone_to_bridge") {
            send(entry?.takeUnless { it.directory } ?: missing(), args, exchange)
        } else {
            if (entry != null) exists()
            download(parent, name, exchange)
            null
        }
        exchange.receipt(thumbnail)
    }

    private suspend fun send(entry: Entry, args: JSONObject, exchange: FileExchange): Thumbnail? {
        val limit = args.getLong("maxBytes")
        val preview = args.optString("onOversize") == "thumbnail" && isMediaMimeType("images", entry.mime)
        ensure()
        val oversize = entry.size?.let { it > limit } ?: (preview && exceedsLimit(entry.uri, limit))
        if (oversize) {
            if (!preview) throw ToolFailure("FILE_TOO_LARGE", text(R.string.err_file_too_large))
            val thumbnail = imageThumbnail(resolver, entry.uri, args, limit, ensure)
            exchange.send(thumbnail.bytes.inputStream(), thumbnail.bytes.size.toLong())
            return thumbnail
        }
        ensure()
        val input = resolver.openInputStream(entry.uri) ?: unavailable()
        input.use { exchange.send(it, entry.size) }
        return null
    }

    // 未知长度的图片先有界探测，选择缩略图时不向 Bridge 发送原图前缀。
    private fun exceedsLimit(uri: Uri, limit: Long): Boolean {
        val input = resolver.openInputStream(uri) ?: unavailable()
        input.use {
            val buffer = ByteArray(65536)
            var size = 0L
            while (size <= limit) {
                ensure()
                val count = it.read(buffer, 0, minOf(buffer.size.toLong(), limit - size + 1).toInt())
                if (count < 0) return false
                if (count == 0) unavailable()
                size += count
            }
        }
        return true
    }

    private suspend fun download(parent: Uri, name: String, exchange: FileExchange) {
        ensure()
        var temporary = DocumentsContract.createDocument(resolver, parent, "application/octet-stream",
            ".phone-bridge-" + UUID.randomUUID()) ?: unavailable()
        var published = false
        try {
            val output = resolver.openOutputStream(temporary, "w") ?: unavailable()
            output.use { exchange.download(it) }
            if (find(parent, name) != null) exists()
            ensure()
            temporary = DocumentsContract.renameDocument(resolver, temporary, name) ?: unavailable()
            if (find(parent, name)?.uri != temporary) exists()
            published = true
        } finally {
            if (!published && !DocumentsContract.deleteDocument(resolver, temporary)) {
                throw ToolFailure("FILE_CLEANUP_FAILED", text(R.string.err_file_cleanup), true)
            }
        }
    }
}
