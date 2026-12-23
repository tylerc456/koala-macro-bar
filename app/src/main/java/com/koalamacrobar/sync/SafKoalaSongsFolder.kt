package com.koalamacrobar.sync

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream

/**
 * [KoalaSongsFolder] backed by the Storage Access Framework tree that Koala's own
 * DocumentsProvider exposes (the "Koala" root in the system folder picker).
 *
 * Uses `DocumentsContract` directly rather than `DocumentFile` so that provider failures
 * surface as the provider's exact exception instead of a silent `null`/`false`.
 */
class SafKoalaSongsFolder(
    context: Context,
    private val treeUri: Uri,
    private val songsDocumentId: String
) : KoalaSongsFolder {

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val songsDirUri: Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, songsDocumentId)

    private fun docUri(documentId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)

    override fun folderFlags(): Int? = flags(songsDocumentId)

    override fun listChildren(): List<FolderEntry> = listChildrenOf(resolver, treeUri, songsDocumentId)

    override fun createFile(name: String, mimeType: String): CreatedDocument {
        val uri = DocumentsContract.createDocument(resolver, songsDirUri, mimeType, name)
            ?: throw IllegalStateException("DocumentsContract.createDocument returned null (provider refused or failed)")
        val id = DocumentsContract.getDocumentId(uri)
        return CreatedDocument(documentId = id, displayName = runCatching { displayName(id) }.getOrNull())
    }

    override fun write(documentId: String, input: InputStream): Long {
        // Mode "w" is used because targets are always freshly created, empty documents.
        val out = resolver.openOutputStream(docUri(documentId), "w")
            ?: throw IllegalStateException("openOutputStream returned null")
        var total = 0L
        out.use { stream ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                stream.write(buf, 0, n)
                total += n
            }
            stream.flush()
        }
        return total
    }

    override fun openInputStream(documentId: String): InputStream =
        resolver.openInputStream(docUri(documentId))
            ?: throw IllegalStateException("openInputStream returned null")

    override fun reportedSize(documentId: String): Long? =
        queryDocument(documentId, Document.COLUMN_SIZE) { c, i -> if (c.isNull(i)) null else c.getLong(i) }

    override fun readBackSize(documentId: String): Long {
        val input = openInputStream(documentId)
        var total = 0L
        input.use { stream ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
            }
        }
        return total
    }

    override fun displayName(documentId: String): String? =
        queryDocument(documentId, Document.COLUMN_DISPLAY_NAME) { c, i -> c.getString(i) }

    override fun flags(documentId: String): Int? =
        queryDocument(documentId, Document.COLUMN_FLAGS) { c, i -> if (c.isNull(i)) null else c.getInt(i) }

    override fun rename(documentId: String, newName: String): String {
        val renamed = DocumentsContract.renameDocument(resolver, docUri(documentId), newName)
            ?: throw IllegalStateException("DocumentsContract.renameDocument returned null (rename unsupported or failed)")
        return DocumentsContract.getDocumentId(renamed)
    }

    override fun delete(documentId: String) {
        val ok = DocumentsContract.deleteDocument(resolver, docUri(documentId))
        if (!ok) throw IllegalStateException("DocumentsContract.deleteDocument returned false")
    }

    private fun <T> queryDocument(documentId: String, column: String, read: (Cursor, Int) -> T?): T? {
        resolver.query(docUri(documentId), arrayOf(column), null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val idx = c.getColumnIndex(column)
            if (idx < 0) return null
            return read(c, idx)
        }
        return null
    }

    companion object {
        private val CHILD_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS
        )

        fun listChildrenOf(resolver: ContentResolver, treeUri: Uri, parentDocumentId: String): List<FolderEntry> {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
            val cursor = resolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
                ?: throw IllegalStateException("Provider returned no cursor when listing children of '$parentDocumentId'")
            val out = mutableListOf<FolderEntry>()
            cursor.use { c ->
                val iId = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                val iName = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                val iMime = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
                val iSize = c.getColumnIndex(Document.COLUMN_SIZE)
                val iMod = c.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                val iFlags = c.getColumnIndex(Document.COLUMN_FLAGS)
                while (c.moveToNext()) {
                    val id = if (iId >= 0) c.getString(iId) else null
                    if (id == null) continue
                    val mime = if (iMime >= 0) c.getString(iMime) else null
                    out += FolderEntry(
                        documentId = id,
                        name = (if (iName >= 0) c.getString(iName) else null).orEmpty(),
                        mimeType = mime,
                        size = if (iSize >= 0 && !c.isNull(iSize)) c.getLong(iSize) else null,
                        lastModified = if (iMod >= 0 && !c.isNull(iMod)) c.getLong(iMod) else null,
                        flags = if (iFlags >= 0 && !c.isNull(iFlags)) c.getInt(iFlags) else 0,
                        isDirectory = mime == Document.MIME_TYPE_DIR
                    )
                }
            }
            return out
        }

        /** Human-readable names for `Document.COLUMN_FLAGS` bits. */
        fun formatDocumentFlags(flags: Int): String {
            val names = listOf(
                Document.FLAG_SUPPORTS_WRITE to "SUPPORTS_WRITE",
                Document.FLAG_SUPPORTS_DELETE to "SUPPORTS_DELETE",
                Document.FLAG_DIR_SUPPORTS_CREATE to "DIR_SUPPORTS_CREATE",
                Document.FLAG_SUPPORTS_RENAME to "SUPPORTS_RENAME",
                Document.FLAG_SUPPORTS_COPY to "SUPPORTS_COPY",
                Document.FLAG_SUPPORTS_MOVE to "SUPPORTS_MOVE",
                Document.FLAG_SUPPORTS_REMOVE to "SUPPORTS_REMOVE",
                Document.FLAG_VIRTUAL_DOCUMENT to "VIRTUAL_DOCUMENT",
                Document.FLAG_DIR_BLOCKS_OPEN_DOCUMENT_TREE to "DIR_BLOCKS_OPEN_DOCUMENT_TREE"
            ).filter { (bit, _) -> flags and bit != 0 }.map { it.second }
            val hex = "0x" + Integer.toHexString(flags)
            return if (names.isEmpty()) "$hex (none of write/delete/create/rename)" else "$hex ${names.joinToString("|")}"
        }
    }
}

/** Resolves a freshly granted tree into a [KoalaGrant], locating the `songs` folder. */
object KoalaTreeResolver {

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    fun resolve(context: Context, treeUri: Uri): KoalaGrant {
        val resolver = context.applicationContext.contentResolver
        val authority = treeUri.authority
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val notes = mutableListOf<String>()

        var rootName: String? = null
        var rootFlags: Int? = null
        try {
            resolver.query(
                rootUri,
                arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    rootName = c.getString(0)
                    rootFlags = if (c.isNull(1)) null else c.getInt(1)
                }
            }
        } catch (t: Throwable) {
            notes += "Could not read tree root: ${describeThrowable(t)}"
        }
        notes += "Root document ID: $rootId"
        rootFlags?.let { notes += "Root flags: ${SafKoalaSongsFolder.formatDocumentFlags(it)}" }

        if (authority == EXTERNAL_STORAGE_AUTHORITY) {
            notes += "WARNING: this is a device storage folder ($authority), not Koala's own provider. " +
                "Reset and pick the 'Koala' root in the picker's side menu instead."
        }

        var songsId: String? = null
        var songsName: String? = null
        var songsFlags: String? = null
        if (rootName?.equals(KoalaSyncConstants.SONGS_FOLDER_NAME, ignoreCase = true) == true) {
            songsId = rootId
            songsName = rootName
            songsFlags = rootFlags?.let { SafKoalaSongsFolder.formatDocumentFlags(it) }
            notes += "The granted folder itself is named '$rootName'; using it as the songs folder."
        } else {
            try {
                val children = SafKoalaSongsFolder.listChildrenOf(resolver, treeUri, rootId)
                val match = children.firstOrNull {
                    it.isDirectory && it.name.equals(KoalaSyncConstants.SONGS_FOLDER_NAME, ignoreCase = true)
                }
                if (match != null) {
                    songsId = match.documentId
                    songsName = match.name
                    songsFlags = SafKoalaSongsFolder.formatDocumentFlags(match.flags)
                } else {
                    val preview = children.take(15).joinToString { (if (it.isDirectory) "[dir] " else "") + it.name }
                    notes += "No 'songs' folder among ${children.size} children: " +
                        preview.ifEmpty { "<empty>" }
                }
            } catch (t: Throwable) {
                notes += "Listing tree root failed: ${describeThrowable(t)}"
            }
        }

        return KoalaGrant(
            treeUri = treeUri.toString(),
            treeName = rootName,
            authority = authority,
            songsDocumentId = songsId,
            songsName = songsName,
            songsFlags = songsFlags,
            detail = notes.joinToString("\n")
        )
    }
}
