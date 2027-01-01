package app.knotwork.android.presentation.ui.common

import android.content.ContentResolver
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import app.knotwork.android.R
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream

/**
 * [ContentResolverPickedDocument], [discardUnwritten] and [save]: a provider's refusal to open
 * or to delete is an answer, never a crash; a document already gone counts as removed; a
 * document the provider will not delete is named, so the user can find the empty file; and a
 * save ends with a whole document or none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PickedDocumentTest {

    private val uri: Uri = Uri.parse(
        "content://com.android.externalstorage.documents/document/primary%3AKnotwork%2Fchat.json",
    )
    private val resolver = mockk<ContentResolver>(relaxed = true)

    @Before
    fun setUp() {
        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } returns true
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentsContract::class)
    }

    @Test
    fun `given a provider that opens the document when opened then its stream is handed out`() {
        val stream = ByteArrayOutputStream()
        every { resolver.openOutputStream(uri, "wt") } returns stream

        assertSame(stream, ContentResolverPickedDocument(resolver, uri).openOutput())
    }

    @Test
    fun `given a provider without a truncating mode when opened then the next mode is asked for`() {
        // `w` alone may keep the end of a longer file: it comes last.
        val stream = ByteArrayOutputStream()
        every { resolver.openOutputStream(uri, "wt") } throws IllegalArgumentException("Unsupported mode: wt")
        every { resolver.openOutputStream(uri, "rwt") } throws FileNotFoundException("Unsupported mode: rwt")
        every { resolver.openOutputStream(uri, "w") } returns stream

        assertSame(stream, ContentResolverPickedDocument(resolver, uri).openOutput())
    }

    @Test
    fun `given a longer file picked to be overwritten when saved then nothing of it is left`() = runTest {
        val file = File.createTempFile("memory", ".json").apply { writeText("the earlier, longer export") }
        val context = ApplicationProvider.getApplicationContext<Context>()

        ContentResolverPickedDocument(context.contentResolver, Uri.fromFile(file))
            .save(StandardTestDispatcher(testScheduler)) { it.write("short".toByteArray()) }

        assertEquals("short", file.readText())
        file.delete()
    }

    @Test
    fun `given the provider tells the size when asked then it is given and a silence is unknown`() {
        val document = ContentResolverPickedDocument(resolver, uri)
        fun answer(size: Any?) = MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(size)) }

        every { resolver.query(uri, any(), null, null, null) } returns answer(512L)
        assertEquals(512L, document.size())
        every { resolver.query(uri, any(), null, null, null) } returns answer(null)
        assertNull("an empty column is not a size of zero", document.size())
        every { resolver.query(uri, any(), null, null, null) } returns null
        assertNull(document.size())
        every { resolver.query(uri, any(), null, null, null) } throws IllegalStateException("provider died")
        assertNull(document.size())
    }

    @Test
    fun `given a provider that lost or refuses the document when opened then there is no stream`() {
        every { resolver.openOutputStream(uri, any()) } throws FileNotFoundException("gone")
        assertNull(ContentResolverPickedDocument(resolver, uri).openOutput())

        every { resolver.openOutputStream(uri, any()) } throws SecurityException("no grant")
        assertNull(ContentResolverPickedDocument(resolver, uri).openOutput())
    }

    @Test
    fun `given each answer of the provider when deleted then only a refusal keeps the document`() {
        val document = ContentResolverPickedDocument(resolver, uri)

        assertTrue(document.delete())
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } throws FileNotFoundException("gone")
        assertTrue("a document already gone is removed", document.delete())
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } throws SecurityException("no")
        assertFalse(document.delete())
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } throws
            UnsupportedOperationException("delete not supported")
        assertFalse(document.delete())
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } throws
            IllegalArgumentException("unknown document")
        assertFalse(document.delete())
        every { DocumentsContract.deleteDocument(any<ContentResolver>(), any()) } throws IllegalStateException("died")
        assertFalse(document.delete())
    }

    @Test
    fun `given the provider names the document when asked then its display name is given`() {
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("chat (1).json")) }
        every { resolver.query(uri, any(), null, null, null) } returns cursor

        assertEquals("chat (1).json", ContentResolverPickedDocument(resolver, uri).displayName())
    }

    @Test
    fun `given a provider that does not say when asked then the address's last segment names the document`() {
        every { resolver.query(uri, any(), null, null, null) } returns null
        assertEquals("primary:Knotwork/chat.json", ContentResolverPickedDocument(resolver, uri).displayName())

        every { resolver.query(uri, any(), null, null, null) } throws IllegalStateException("provider died")
        assertEquals("primary:Knotwork/chat.json", ContentResolverPickedDocument(resolver, uri).displayName())
    }

    @Test
    fun `given a document that is deleted when discarded then it is removed`() = runTest {
        val outcome = FakePickedDocument().discardUnwritten(StandardTestDispatcher(testScheduler))

        assertEquals(UnwrittenDocument.Removed, outcome)
    }

    @Test
    fun `given a document its provider will not delete when discarded then its name is given`() = runTest {
        val outcome = FakePickedDocument(name = "journal.json", deletes = false)
            .discardUnwritten(StandardTestDispatcher(testScheduler))

        assertEquals(UnwrittenDocument.Left("journal.json"), outcome)
    }

    @Test
    fun `given an existing file picked to be overwritten when discarded then it stays as it was`() = runTest {
        val picked = FakePickedDocument(size = 11_000_000)

        assertEquals(UnwrittenDocument.Untouched, picked.discardUnwritten(StandardTestDispatcher(testScheduler)))
        assertFalse("it may be the only copy of an earlier export", picked.deleteAsked)
    }

    @Test
    fun `given a provider that does not say the size when discarded then the file is named and not deleted`() =
        runTest {
            val picked = FakePickedDocument(name = "memory.json", size = null)

            val outcome = picked.discardUnwritten(StandardTestDispatcher(testScheduler))

            assertEquals(UnwrittenDocument.Left("memory.json"), outcome)
            assertFalse("a file is never deleted on a guess", picked.deleteAsked)
        }

    @Test
    fun `given a writer that fails before its first byte when saved then an existing file is not opened`() = runTest {
        // Opening truncates: a read that fails or a heap that runs out must not cost the earlier export.
        val picked = FakePickedDocument(size = 11_000_000)

        val outcome = picked.save(StandardTestDispatcher(testScheduler)) { throw OutOfMemoryError("Java heap space") }

        assertEquals(UnwrittenDocument.Untouched, (outcome as PickedDocumentSave.Failed).document)
        assertEquals(0, picked.openCount)
        assertFalse(picked.deleteAsked)
    }

    @Test
    fun `given an existing file when its writing fails midway then what is left of it is removed`() = runTest {
        val picked = FakePickedDocument(size = 11_000_000, failOnWrite = true)

        val outcome = picked.save(StandardTestDispatcher(testScheduler)) { it.write(1) }

        assertEquals(UnwrittenDocument.Removed, (outcome as PickedDocumentSave.Failed).document)
        assertTrue(picked.deleteAsked)
    }

    @Test
    fun `given a writer that writes nothing when saved then an existing file is emptied`() = runTest {
        val picked = FakePickedDocument(size = 11_000_000)

        val outcome = picked.save(StandardTestDispatcher(testScheduler)) { }

        assertEquals(PickedDocumentSave.Saved(Unit), outcome)
        assertEquals("opening is what truncates it", 1, picked.openCount)
        assertTrue(picked.stream.closed)
    }

    @Test
    fun `given a writer that finishes when saved then the document is kept and closed`() = runTest {
        val picked = FakePickedDocument()

        val outcome = picked.save(StandardTestDispatcher(testScheduler)) {
            it.write("content".toByteArray())
            7
        }

        assertEquals(PickedDocumentSave.Saved(7), outcome)
        assertEquals("content", picked.bytes.toString(Charsets.UTF_8))
        assertTrue(picked.stream.closed)
        assertFalse(picked.deleteAsked)
    }

    @Test
    fun `given a document that will not open when saved then it is removed and no cause is named`() = runTest {
        val picked = FakePickedDocument(opens = false)

        val outcome = picked.save(StandardTestDispatcher(testScheduler)) { it.write(1) }

        assertEquals(PickedDocumentSave.Failed(UnwrittenDocument.Removed, cause = null), outcome)
        assertTrue(picked.deleteAsked)
    }

    @Test
    fun `given any failure on the way when saved then the unfinished document is removed`() = runTest {
        // A writer that fails before its first byte, one that runs out of memory, a full disk,
        // and a provider that goes away as the stream is closed.
        val failures = listOf<Pair<FakePickedDocument, (OutputStream) -> Unit>>(
            FakePickedDocument() to { throw IllegalStateException("store closed") },
            FakePickedDocument() to { throw OutOfMemoryError("Java heap space") },
            FakePickedDocument(failOnWrite = true) to { it.write(1) },
            FakePickedDocument(failOnClose = true) to { it.write(1) },
        )
        failures.forEach { (picked, write) ->
            val outcome = picked.save(StandardTestDispatcher(testScheduler)) { write(it) }

            val failed = outcome as PickedDocumentSave.Failed
            assertEquals(UnwrittenDocument.Removed, failed.document)
            assertTrue("${failed.cause}: the document must be removed", picked.deleteAsked)
            assertEquals(
                "${failed.cause}: an opened stream must be closed",
                picked.openCount == 1,
                picked.stream.closed,
            )
        }
    }

    @Test
    fun `given the caller is cancelled as an unwritten document is discarded then it is still removed`() = runTest {
        val picked = FakePickedDocument()
        // Undispatched: it is waiting for the I/O dispatcher when the cancellation comes.
        val discarding = launch(start = CoroutineStart.UNDISPATCHED) {
            picked.discardUnwritten(StandardTestDispatcher(testScheduler))
        }

        discarding.cancelAndJoin()

        assertTrue("the empty file the picker created stayed", picked.deleteAsked)
    }

    @Test
    fun `given the caller is cancelled while saving when it ends then the document is whole`() = runTest {
        val picked = FakePickedDocument()
        val saving = launch {
            picked.save(StandardTestDispatcher(testScheduler)) {
                it.write("first half, ".toByteArray())
                delay(1_000)
                it.write("second half".toByteArray())
            }
        }
        advanceTimeBy(500)

        saving.cancelAndJoin()

        assertEquals("first half, second half", picked.bytes.toString(Charsets.UTF_8))
        assertTrue(picked.stream.closed)
        assertFalse(picked.deleteAsked)
    }

    @Test
    fun `given a failed save when told then a document left behind is named`() {
        val notSaved = UiText(R.string.memory_msg_export_error)

        assertEquals(notSaved, PickedDocumentSave.Failed(UnwrittenDocument.Removed, cause = null).messageOr(notSaved))
        assertEquals(
            UiText.of(R.string.export_empty_file_left, "memory.json"),
            PickedDocumentSave.Failed(UnwrittenDocument.Left("memory.json"), cause = null).messageOr(notSaved),
        )
    }
}
