package com.koalamacrobar.sync

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Pure JVM geometry & color spec for Koala's app-wide `bg.png` halo highlighting the Bank A
 * top-left pad (pad 0) slot, calibrated to 1080x2340 portrait aspect (see `koala-song-look.md`).
 */
data class KoalaHaloBgSpec(
    val width: Int = DEFAULT_WIDTH,
    val height: Int = DEFAULT_HEIGHT,
    val backgroundColor: Int = DEFAULT_BG_COLOR,
    val haloColor: Int = DEFAULT_HALO_COLOR,
    val labelColor: Int = DEFAULT_LABEL_COLOR,
    val haloLeftFraction: Float = DEFAULT_HALO_LEFT_FRACTION,
    val haloTopFraction: Float = DEFAULT_HALO_TOP_FRACTION,
    val haloRightFraction: Float = DEFAULT_HALO_RIGHT_FRACTION,
    val haloBottomFraction: Float = DEFAULT_HALO_BOTTOM_FRACTION,
    val cornerRadiusPx: Float = DEFAULT_CORNER_RADIUS_PX,
    val topLabel: String = "BANK A",
    val bottomLabel: String = "INSTRUCTIONS"
) {
    fun haloBoundsPx(): IntArray = intArrayOf(
        (haloLeftFraction * width).roundToInt().coerceIn(0, width),
        (haloTopFraction * height).roundToInt().coerceIn(0, height),
        (haloRightFraction * width).roundToInt().coerceIn(0, width),
        (haloBottomFraction * height).roundToInt().coerceIn(0, height)
    )

    companion object {
        const val DEFAULT_WIDTH = 1080
        const val DEFAULT_HEIGHT = 2340
        const val DEFAULT_BG_COLOR = 0xFF140A24.toInt() // RGB(20, 10, 36)
        const val DEFAULT_HALO_COLOR = 0xFFFDD101.toInt() // Koala Yellow RGB(253, 209, 1)
        const val DEFAULT_LABEL_COLOR = 0xFF000000.toInt()
        const val DEFAULT_HALO_LEFT_FRACTION = 0.004f
        const val DEFAULT_HALO_TOP_FRACTION = 0.462f
        const val DEFAULT_HALO_RIGHT_FRACTION = 0.262f
        const val DEFAULT_HALO_BOTTOM_FRACTION = 0.600f
        const val DEFAULT_CORNER_RADIUS_PX = 36f
    }
}

/** Result of attempting to write Koala's app-wide `bg.png` halo into the granted Koala root. */
sealed interface HaloBgWriteResult {
    data class Success(
        val fileName: String,
        val bytesWritten: Long,
        val replacedExisting: Boolean,
        val note: String? = null
    ) : HaloBgWriteResult

    data class Failure(
        val reason: String
    ) : HaloBgWriteResult
}

/**
 * Minimal SAF surface for Koala's root folder (parent of `songs/`, where Koala stores app-wide
 * `bg.png`). Decoupled from Android's `DocumentsContract` for pure JVM unit testing.
 */
interface KoalaRootFolder {
    val authority: String?
    val rootName: String?
    fun rootFlags(): Int?
    fun listChildren(): List<FolderEntry>
    fun createFile(name: String, mimeType: String): CreatedDocument
    fun write(documentId: String, input: InputStream): Long
    fun readBackSize(documentId: String): Long
    fun reportedSize(documentId: String): Long?
    fun displayName(documentId: String): String?
    fun rename(documentId: String, newName: String): String
    fun delete(documentId: String)
}

/**
 * Writes Koala's app-wide `bg.png` halo image into the granted Koala SAF root directory.
 *
 * Safety invariants:
 * - Refuses device external storage (`com.android.externalstorage.documents`) or grants pointing
 *   directly at `songs/` instead of Koala's root folder.
 * - Never touches `songs/` or any `.koala` file; only creates/replaces `bg.png` (and temporary
 *   `bg.png.partial`).
 * - Verifies byte count before deleting any previous `bg.png` or finalizing.
 */
class KoalaHaloBgWriter(
    private val rootFolder: KoalaRootFolder,
    private val pngBytesProvider: () -> ByteArray,
    private val log: (String) -> Unit = {}
) {

    fun writeHaloBg(): HaloBgWriteResult {
        if (rootFolder.authority == EXTERNAL_STORAGE_AUTHORITY) {
            return HaloBgWriteResult.Failure(
                "Granted folder is device storage (${rootFolder.authority}), not Koala's own provider. " +
                    "Reset grant and pick the 'Koala' root first."
            )
        }

        if (rootFolder.rootName?.equals(KoalaSyncConstants.SONGS_FOLDER_NAME, ignoreCase = true) == true) {
            return HaloBgWriteResult.Failure(
                "Granted folder is '${rootFolder.rootName}' instead of Koala's root folder. " +
                    "Reset grant and pick the top-level 'Koala' root to write app-wide bg.png."
            )
        }

        val pngBytes = try {
            pngBytesProvider()
        } catch (t: Throwable) {
            return HaloBgWriteResult.Failure("Failed to render bg.png: ${describeThrowable(t)}")
        }
        if (pngBytes.size < PNG_SIGNATURE.size || !hasPngSignature(pngBytes)) {
            return HaloBgWriteResult.Failure("Rendered bg.png bytes are not a valid PNG image.")
        }

        val expectedSize = pngBytes.size.toLong()
        val children = try {
            rootFolder.listChildren()
        } catch (t: Throwable) {
            return HaloBgWriteResult.Failure("Could not list Koala root folder: ${describeThrowable(t)}")
        }

        val existingBg = children.firstOrNull {
            !it.isDirectory && it.name.equals(KoalaSyncConstants.HALO_BG_FILE_NAME, ignoreCase = true)
        }
        val partialName = KoalaSyncConstants.HALO_BG_FILE_NAME + KoalaSyncConstants.PARTIAL_SUFFIX

        // Clean up any stale partial from an earlier failed bg write.
        children.firstOrNull { !it.isDirectory && it.name.equals(partialName, ignoreCase = true) }?.let { stale ->
            runCatching { rootFolder.delete(stale.documentId) }
        }

        log("Halo bg: writing ${KoalaSyncConstants.HALO_BG_FILE_NAME} (${KoalaSongSyncer.formatBytes(expectedSize)}) to Koala root…")

        val notes = mutableListOf<String>()
        var partialDocId: String? = null
        try {
            val partial = rootFolder.createFile(partialName, KoalaSyncConstants.WRITE_MIME_TYPE)
            partialDocId = partial.documentId
            writeAndVerify(partial.documentId, pngBytes, expectedSize, "temp bg.png")

            if (existingBg != null) {
                rootFolder.delete(existingBg.documentId)
            }

            val finalDocId = try {
                rootFolder.rename(partial.documentId, KoalaSyncConstants.HALO_BG_FILE_NAME).also {
                    partialDocId = null
                }
            } catch (renameErr: Throwable) {
                notes += "rename unsupported; wrote bg.png directly"
                runCatching { rootFolder.delete(partial.documentId) }
                partialDocId = null
                val direct = rootFolder.createFile(
                    KoalaSyncConstants.HALO_BG_FILE_NAME,
                    KoalaSyncConstants.PNG_MIME_TYPE
                )
                try {
                    writeAndVerify(direct.documentId, pngBytes, expectedSize, "bg.png")
                } catch (writeErr: Throwable) {
                    runCatching { rootFolder.delete(direct.documentId) }
                    throw writeErr
                }
                direct.documentId
            }

            val finalName = runCatching { rootFolder.displayName(finalDocId) }.getOrNull()
                ?: runCatching { rootFolder.listChildren().firstOrNull { it.documentId == finalDocId }?.name }.getOrNull()
            if (finalName != null && !finalName.equals(KoalaSyncConstants.HALO_BG_FILE_NAME, ignoreCase = true)) {
                notes += "provider named file '$finalName'"
            }

            val resultName = finalName ?: KoalaSyncConstants.HALO_BG_FILE_NAME
            val noteText = notes.joinToString("; ").ifBlank { null }
            log(
                "Halo bg written: $resultName (${KoalaSongSyncer.formatBytes(expectedSize)})" +
                    (if (existingBg != null) " [replaced existing]" else "") +
                    (if (noteText != null) " ($noteText)" else "")
            )
            return HaloBgWriteResult.Success(
                fileName = resultName,
                bytesWritten = expectedSize,
                replacedExisting = existingBg != null,
                note = noteText
            )
        } catch (t: Throwable) {
            partialDocId?.let { id -> runCatching { rootFolder.delete(id) } }
            val msg = "Could not write ${KoalaSyncConstants.HALO_BG_FILE_NAME}: ${describeThrowable(t)}"
            log("Halo bg failed: $msg")
            return HaloBgWriteResult.Failure(msg)
        }
    }

    private fun writeAndVerify(docId: String, bytes: ByteArray, expectedSize: Long, label: String) {
        val written = ByteArrayInputStream(bytes).use { rootFolder.write(docId, it) }
        if (written != expectedSize) {
            throw IllegalStateException("wrote $written bytes to $label, expected $expectedSize")
        }
        val verified = runCatching { rootFolder.readBackSize(docId) }.getOrNull()
            ?: runCatching { rootFolder.reportedSize(docId) }.getOrNull()
            ?: throw IllegalStateException("could not verify $label size")
        if (verified != expectedSize) {
            throw IllegalStateException("$label verified size $verified != expected $expectedSize")
        }
    }

    companion object {
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )

        fun hasPngSignature(bytes: ByteArray): Boolean {
            if (bytes.size < PNG_SIGNATURE.size) return false
            for (i in PNG_SIGNATURE.indices) {
                if (bytes[i] != PNG_SIGNATURE[i]) return false
            }
            return true
        }
    }
}

/** Android Canvas renderer producing Koala's app-wide `bg.png` halo PNG bytes (standard RGB). */
object KoalaHaloBgRenderer {
    fun renderPngBytes(spec: KoalaHaloBgSpec = KoalaHaloBgSpec()): ByteArray {
        val bitmap = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(spec.backgroundColor)

            val bounds = spec.haloBoundsPx()
            val rect = RectF(
                bounds[0].toFloat(),
                bounds[1].toFloat(),
                bounds[2].toFloat(),
                bounds[3].toFloat()
            )
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = spec.haloColor
            }
            canvas.drawRoundRect(rect, spec.cornerRadiusPx, spec.cornerRadiusPx, fillPaint)

            // Crisp subtle inner highlight border
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = Color.argb(180, 255, 255, 255)
            }
            canvas.drawRoundRect(rect, spec.cornerRadiusPx, spec.cornerRadiusPx, strokePaint)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = spec.labelColor
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = (spec.width * 0.025f).coerceIn(20f, 32f)
            }
            val cx = rect.centerX()
            canvas.drawText(spec.topLabel, cx, rect.top + textPaint.textSize + 10f, textPaint)
            canvas.drawText(spec.bottomLabel, cx, rect.bottom - 14f, textPaint)

            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            check(ok) { "Bitmap PNG compression failed" }
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}

/** SAF-backed [KoalaRootFolder] wrapping the root document of a granted Koala tree URI. */
class SafKoalaRootFolder(
    context: Context,
    private val treeUri: Uri,
    override val rootName: String?
) : KoalaRootFolder {

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val delegate = SafKoalaSongsFolder(context, treeUri, rootDocId)

    override val authority: String?
        get() = treeUri.authority

    override fun rootFlags(): Int? = delegate.folderFlags()
    override fun listChildren(): List<FolderEntry> = delegate.listChildren()
    override fun createFile(name: String, mimeType: String): CreatedDocument = delegate.createFile(name, mimeType)
    override fun write(documentId: String, input: InputStream): Long = delegate.write(documentId, input)
    override fun readBackSize(documentId: String): Long = delegate.readBackSize(documentId)
    override fun reportedSize(documentId: String): Long? = delegate.reportedSize(documentId)
    override fun displayName(documentId: String): String? = delegate.displayName(documentId)
    override fun rename(documentId: String, newName: String): String = delegate.rename(documentId, newName)
    override fun delete(documentId: String) = delegate.delete(documentId)
}
