package app.knotwork.android.presentation.ui.common

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import app.knotwork.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream

/**
 * A document the user picked in the system's create-document picker to save something
 * into. The picker has already created it — empty — by the time the app hears back, so
 * every answer to a pick ends one of two ways: the content written into it, or the
 * document removed again ([save]). The exception is an existing file picked to
 * be overwritten: until it is opened it still holds what it held, and it is left alone.
 *
 * The second way matters because what the app meant to write can be gone when the picker
 * returns: Android may end the app's process while the picker is open, and content kept
 * only in a screen's composition does not survive a rotation. An empty file left where the
 * user chose to save looks like a saved export and holds nothing. So each save-to-file
 * point holds its content in a ViewModel across the picker ([saveText]), or reads it when the
 * document arrives ([save]), and answers the pick with one of these; `PickedDocumentCensusTest` keeps
 * every `CreateDocument` launcher on this path or names why it is not.
 *
 * Every call blocks on the document's provider: make it off the main thread.
 */
interface PickedDocument {

    /**
     * Opens the document for writing, emptied of whatever it held.
     *
     * @return The stream, owned by the caller; `null` when the provider refuses the
     *   document or has lost it.
     */
    fun openOutput(): OutputStream?

    /**
     * Deletes the document.
     *
     * @return `true` when it is gone (a document already gone counts), `false` when the
     *   provider refused or cannot delete documents.
     */
    fun delete(): Boolean

    /**
     * The document's size, as its provider tells it.
     *
     * @return The size in bytes — more than zero for an existing file the user picked to
     *   overwrite — or `null` when the provider does not say.
     */
    fun size(): Long?

    /**
     * The document's name as the user's file manager shows it.
     *
     * @return The provider's display name, else the last segment of the document's
     *   address — never empty for a document the picker returned.
     */
    fun displayName(): String
}

/**
 * What became of a picked document nothing was written into.
 */
sealed interface UnwrittenDocument {

    /** The document was deleted: nothing is left where the user chose to save. */
    data object Removed : UnwrittenDocument

    /**
     * The document holds something from before: an existing file the user picked to overwrite.
     * It was left as it was.
     */
    data object Untouched : UnwrittenDocument

    /**
     * The document is still there, empty or unfinished, because its provider would not
     * delete it — or would not say what it holds, and then it may be an existing file. The
     * user has to be told its name, to look and remove it.
     *
     * @property fileName The left document's name ([PickedDocument.displayName]).
     */
    data class Left(val fileName: String) : UnwrittenDocument
}

/**
 * Removes a picked document that will not be written — the content was gone when the
 * picker returned, could not be rendered, or the document would not open.
 *
 * Only a document its provider reports as empty is deleted: one with content is an existing
 * file the user picked to overwrite, perhaps the only copy of an earlier export, and a size
 * the provider does not tell is no reason to guess.
 *
 * @param ioDispatcher Dispatcher carrying the provider calls; injected so a test can
 *   drive it on the test scheduler.
 * @return [UnwrittenDocument.Removed]; [UnwrittenDocument.Untouched] for an existing file; or
 *   [UnwrittenDocument.Left] with the name the user needs to find the file.
 */
suspend fun PickedDocument.discardUnwritten(ioDispatcher: CoroutineDispatcher = Dispatchers.IO): UnwrittenDocument =
    withContext(NonCancellable + ioDispatcher) {
        val size = size()
        if (size != null && size > 0) UnwrittenDocument.Untouched else remove(mayDelete = size != null)
    }

/**
 * Deletes the document, or names it for the user to delete.
 *
 * @param mayDelete `false` when what it holds is not known to be worthless.
 */
private fun PickedDocument.remove(mayDelete: Boolean): UnwrittenDocument =
    if (mayDelete && delete()) UnwrittenDocument.Removed else UnwrittenDocument.Left(displayName())

/**
 * How a [save] into a picked document ended.
 *
 * @param T What the writer returned.
 */
sealed interface PickedDocumentSave<out T> {

    /**
     * The document holds the content.
     *
     * @property value What the writer returned.
     */
    data class Saved<T>(val value: T) : PickedDocumentSave<T>

    /**
     * The document does not hold the content.
     *
     * @property document What became of the document.
     * @property cause What the writer failed with; `null` when the document would not open.
     */
    data class Failed(val document: UnwrittenDocument, val cause: Throwable?) : PickedDocumentSave<Nothing>
}

/**
 * Lets [write] fill the document and closes it — or removes what was left unfinished.
 *
 * The document is opened at [write]'s first byte, because opening empties it: a writer
 * that renders everything first and fails there costs the user nothing of an existing file.
 * Once started, the save runs to its end even if the caller is cancelled: a user who leaves the
 * screen meanwhile finds a whole file or none. So [write] must not wait for anything that ends
 * with the caller, such as a flow shared in its scope.
 *
 * @param T What [write] returns.
 * @param ioDispatcher Dispatcher carrying the provider calls and [write]; injected so a test can
 *   drive it on the test scheduler.
 * @param write Fills the stream. It may close it; the stream is closed here in any case.
 * @return How the save ended.
 */
suspend fun <T> PickedDocument.save(
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    write: suspend (OutputStream) -> T,
): PickedDocumentSave<T> = withContext(NonCancellable + ioDispatcher) {
    val output = OpenedAtFirstByte(this@save)
    try {
        val value = output.use {
            val written = write(it)
            it.open()
            written
        }
        PickedDocumentSave.Saved(value)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // Throwable, not Exception: rendering a large document can exhaust the heap, and that
        // is a failed save rather than a reason to take the app down.
        Timber.w(e, "A save into a picked document failed")
        // Once opened, the document holds our unfinished content and nothing else.
        val left = if (output.opened) remove(mayDelete = true) else discardUnwritten(ioDispatcher)
        PickedDocumentSave.Failed(left, cause = e.takeUnless { output.refused })
    }
}

/**
 * A [save] of text the save point held across the picker.
 *
 * @param text The text; `null` when there is none — it did not survive the picker, or could
 *   not be rendered — and the document is discarded.
 * @param ioDispatcher Dispatcher carrying the provider calls and the write.
 * @return How the save ended.
 */
suspend fun PickedDocument.saveText(
    text: String?,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): PickedDocumentSave<Unit> = if (text == null) {
    PickedDocumentSave.Failed(discardUnwritten(ioDispatcher), cause = null)
} else {
    save(ioDispatcher) { it.write(ExportDocumentHandOff.bytes(text)) }
}

/**
 * The stream of a [save]: opens [document] when the first byte is written.
 *
 * @property document The document to write into.
 */
private class OpenedAtFirstByte(private val document: PickedDocument) : OutputStream() {

    private var target: OutputStream? = null

    /** Whether the document was opened, and so emptied. */
    val opened: Boolean get() = target != null

    /** Whether the document would not open. */
    var refused = false
        private set

    /**
     * Opens the document unless it is open.
     *
     * @return The document's stream.
     * @throws IOException When the document would not open.
     */
    fun open(): OutputStream = target ?: document.openOutput()?.also { target = it } ?: run {
        refused = true
        throw IOException("the picked document would not open")
    }

    override fun write(b: Int) = open().write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = open().write(b, off, len)

    override fun flush() {
        target?.flush()
    }

    override fun close() {
        target?.close()
    }
}

/**
 * What to tell the user about this failure.
 *
 * @param notSaved The words when there is nothing for the user to clean up.
 * @return [notSaved], or the name of the document the user has to look at.
 */
fun PickedDocumentSave.Failed.messageOr(notSaved: UiText): UiText = when (val left = document) {
    UnwrittenDocument.Removed, UnwrittenDocument.Untouched -> notSaved
    is UnwrittenDocument.Left -> UiText.of(R.string.export_empty_file_left, left.fileName)
}

/**
 * A [PickedDocument] behind the `content:` address the create-document picker returned.
 *
 * @property resolver Resolver of the picked document's provider.
 * @property uri The address the picker returned.
 */
class ContentResolverPickedDocument(private val resolver: ContentResolver, private val uri: Uri) : PickedDocument {

    override fun openOutput(): OutputStream? = WRITE_MODES.firstNotNullOfOrNull(::openIn)

    /** Opens the document in [mode], or `null` when its provider refuses the mode or the document. */
    @SuppressLint("Recycle") // Returned to the caller, who closes it.
    private fun openIn(mode: String): OutputStream? = try {
        resolver.openOutputStream(uri, mode)
    } catch (e: IOException) {
        // `openOutputStream` declares FileNotFoundException: a provider that created
        // the document and then lost it, or one without this mode.
        Timber.w(e, "A picked document could not be opened in mode %s", mode)
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "A picked document's provider has no mode %s", mode)
        null
    } catch (e: UnsupportedOperationException) {
        Timber.w(e, "A picked document's provider has no mode %s", mode)
        null
    } catch (e: SecurityException) {
        // A provider that offered the document and then refused to open it.
        Timber.w(e, "A picked document's provider refused to open it")
        null
    }

    override fun delete(): Boolean = try {
        DocumentsContract.deleteDocument(resolver, uri)
    } catch (e: FileNotFoundException) {
        Timber.i(e, "A picked document to delete was already gone")
        true
    } catch (e: SecurityException) {
        Timber.i(e, "A picked document's provider refused to delete it")
        false
    } catch (e: UnsupportedOperationException) {
        Timber.i(e, "A picked document's provider cannot delete documents")
        false
    } catch (e: IllegalArgumentException) {
        Timber.i(e, "A picked document's provider refused to delete it")
        false
    } catch (e: RuntimeException) {
        // A provider that died mid-call surfaces as a bare runtime exception.
        Timber.w(e, "A picked document's provider failed while deleting it")
        false
    }

    override fun size(): Long? = query(OpenableColumns.SIZE) { getLong(it) }

    override fun displayName(): String =
        query(OpenableColumns.DISPLAY_NAME) { getString(it) } ?: uri.lastPathSegment.orEmpty()

    /** What the provider tells about the document in [column], or `null` when it does not say. */
    private fun <T> query(column: String, read: Cursor.(Int) -> T): T? = try {
        resolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(column)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.read(index) else null
        }
    } catch (e: RuntimeException) {
        Timber.i(e, "A picked document's %s could not be read", column)
        null
    }

    private companion object {
        /** Truncating modes first: `w` alone may keep the end of a longer file ([ContentResolver.openOutputStream]). */
        val WRITE_MODES = listOf("wt", "rwt", "w")
    }
}
