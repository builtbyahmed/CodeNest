package com.codenest.ide

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Shows the projects kept in root (app storage) in the phone's Files app and
 * in every "open file" picker, as a location called "CodeNest":
 *
 *   CodeNest (root)/projects/<project>/...
 *   CodeNest (root)/claude/<project>/..., antigravity/<project>/... (older projects)
 *
 * Only that folder is exposed (never logins or the rest of the app's data).
 * Document ids are paths relative to it; every id is checked to stay inside.
 */
class CodeNestDocumentsProvider : DocumentsProvider() {

    private val tag = "CodeNest/Docs"

    private val defaultRootProjection = arrayOf(
        Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES
    )
    private val defaultDocumentProjection = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE
    )

    private fun base(): File {
        val ctx = context ?: throw IllegalStateException("no context")
        return SharedStorage.rootProjectsDir(LinuxEnvironment.userHomeDir(ctx)).apply {
            mkdirs()
            File(this, SharedStorage.SHARED_GROUP).mkdirs()
        }
    }

    private fun idOf(file: File): String {
        val rel = file.canonicalFile.relativeTo(base().canonicalFile).path
        return if (rel.isEmpty()) ROOT_DOC else rel
    }

    private fun fileOf(id: String): File {
        val b = base().canonicalFile
        val f = if (id == ROOT_DOC) b else File(b, id).canonicalFile
        if (f != b && !f.path.startsWith(b.path + File.separator)) {
            Log.w(tag, "🛑 [fileOf]: rejected id outside the root projects: $id")
            throw FileNotFoundException("not a CodeNest document: $id")
        }
        return f
    }

    override fun onCreate(): Boolean {
        Log.i(tag, "⚙️ [onCreate]: CodeNest documents provider")
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        Log.i(tag, "⚙️ [queryRoots]")
        val c = MatrixCursor(projection ?: defaultRootProjection)
        val b = base()
        c.newRow().apply {
            add(Root.COLUMN_ROOT_ID, "codenest-root")
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            add(Root.COLUMN_TITLE, "CodeNest")
            add(Root.COLUMN_SUMMARY, "Projects kept in root")
            add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_AVAILABLE_BYTES, b.freeSpace)
        }
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: defaultDocumentProjection)
        addRow(c, fileOf(documentId))
        return c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        Log.i(tag, "⚙️ [queryChildDocuments]: $parentDocumentId")
        val c = MatrixCursor(projection ?: defaultDocumentProjection)
        val b = base().canonicalFile
        fileOf(parentDocumentId).listFiles()
            // A symlink that leads out of the root projects is not shown.
            ?.filter { it.canonicalFile.path.startsWith(b.path + File.separator) }
            ?.sortedBy { it.name.lowercase() }?.forEach { addRow(c, it) }
        return c
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = fileOf(parentDocumentId)
        val child = fileOf(documentId)
        return child.path.startsWith(parent.path + File.separator)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        Log.i(tag, "🚀 [openDocument]: $documentId ($mode)")
        val f = fileOf(documentId)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        Log.i(tag, "🚀 [createDocument]: $displayName in $parentDocumentId")
        val parent = fileOf(parentDocumentId)
        if (displayName.contains('/') || displayName == "." || displayName == "..") throw FileNotFoundException("bad name")
        var f = File(parent, displayName)
        var n = 1
        while (f.exists()) f = File(parent, "$displayName ($n)").also { n++ }
        val ok = if (mimeType == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile()
        if (!ok) throw FileNotFoundException("cannot create $displayName")
        return idOf(f)
    }

    override fun deleteDocument(documentId: String) {
        val f = fileOf(documentId)
        if (documentId == ROOT_DOC || f.parentFile?.canonicalFile == base().canonicalFile) {
            // The agent folders themselves stay.
            throw FileNotFoundException("the CodeNest folders cannot be deleted")
        }
        Log.i(tag, "🛑 [deleteDocument]: $documentId")
        if (!f.deleteRecursively()) throw FileNotFoundException("cannot delete $documentId")
    }

    override fun getDocumentType(documentId: String): String = mimeOf(fileOf(documentId))

    private fun mimeOf(f: File): String =
        if (f.isDirectory) Document.MIME_TYPE_DIR
        else MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"

    private fun addRow(c: MatrixCursor, f: File) {
        var flags = 0
        if (f.isDirectory) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        else if (f.canWrite()) flags = flags or Document.FLAG_SUPPORTS_WRITE
        val isAgentFolder = f.parentFile?.canonicalFile == base().canonicalFile
        if (f.canonicalFile != base().canonicalFile && !isAgentFolder) flags = flags or Document.FLAG_SUPPORTS_DELETE
        c.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, idOf(f))
            add(Document.COLUMN_MIME_TYPE, mimeOf(f))
            add(Document.COLUMN_DISPLAY_NAME, if (f.canonicalFile == base().canonicalFile) "CodeNest" else f.name)
            add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, if (f.isFile) f.length() else null)
        }
    }

    private companion object {
        const val ROOT_DOC = "."
    }
}
