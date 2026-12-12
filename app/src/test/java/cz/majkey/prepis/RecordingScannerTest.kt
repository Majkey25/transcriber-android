package cz.majkey.prepis

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RecordingScannerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val tree = Uri.parse("content://recordings/tree/folder")
    private val columns = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )

    @Test
    fun `a missing cursor is a read failure but a complete empty folder is valid`() {
        val scanner = RecordingScanner(context)
        useCursor(null)
        assertFailsWith<IOException> { scanner.scan(tree) }

        useCursor(MatrixCursor(columns))
        assertTrue(scanner.scan(tree).isEmpty())
    }

    @Test
    fun `a loading upgrade scan cannot make older audio eligible for automatic cloud work on retry`() = runBlocking {
        FolderStore(context).save(tree)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        try {
            val scanner = RecordingScanner(context)
            val queue = CloudTranscriptionQueue(context)
            val profile = TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH)
            val manager = WorkManager.getInstance(context)
            suspend fun refresh(vararg ids: String, loading: Boolean = false): List<Recording> {
                val cursor = MatrixCursor(columns)
                for (id in ids) cursor.newRow().add(id).add("$id.m4a").add(1).add(1)
                cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, loading) }
                useCursor(cursor)
                return scanner.scan(tree).also { queue.enqueueMissing(it, profile) }
            }

            val first = runCatching { refresh("old", loading = true) }
            refresh("old", "delayed")
            assertTrue(manager.getWorkInfosByTag(CloudTranscriptionWorker.GLOBAL_TAG).get().isEmpty())
            assertIs<IOException>(first.exceptionOrNull())

            val added = refresh("old", "delayed", "new").single { it.name == "new.m4a" }
            val job = manager.getWorkInfosByTag(CloudTranscriptionWorker.GLOBAL_TAG).get().single()
            assertTrue(added.admissionTag(profile) in job.tags)
        } finally {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
    }

    @Test
    fun `provider errors and truncated results discard all rows and close the cursor`() {
        val error = MatrixCursor(columns).apply {
            extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Unavailable") }
        }
        val page = MatrixCursor(columns).apply {
            extras = Bundle().apply { putInt(ContentResolver.EXTRA_TOTAL_COUNT, 2) }
        }
        val interrupted = object : MatrixCursor(columns) {
            override fun getCount() = 2
            override fun onMove(oldPosition: Int, newPosition: Int) = newPosition == 0
        }
        for (cursor in listOf(error, page, interrupted)) {
            cursor.newRow().add("one").add("one.m4a").add(1).add(1)
            useCursor(cursor)
            assertFailsWith<IOException> { RecordingScanner(context).scan(tree) }
            assertTrue(cursor.isClosed)
        }
    }

    @Test
    fun `a missing name or audio identity cannot silently omit a recording`() {
        for ((id, name) in listOf("two" to null, "two" to " ", null to "two.m4a", "" to "two.m4a")) {
            val cursor = MatrixCursor(columns)
            cursor.newRow().add("one").add("one.m4a").add(1).add(1)
            cursor.newRow().add(id).add(name).add(1).add(1)
            useCursor(cursor)
            assertFailsWith<IOException> { RecordingScanner(context).scan(tree) }
            assertTrue(cursor.isClosed)
        }
    }

    @Test
    fun `oversized inventories including non audio rows fail without a partial list`() {
        val cursor = MatrixCursor(columns)
        repeat(MAX_FOLDER_DOCUMENTS + 1) { cursor.newRow().add("$it").add("other.txt").add(1).add(1) }
        useCursor(cursor)
        assertFailsWith<RecordingScanLimitException> { RecordingScanner(context).scan(tree) }
        assertTrue(cursor.isClosed)
    }

    @Test
    fun `duplicate document rows are unique and changed files receive new versions`() {
        fun scan(size: Long): Recording {
            val cursor = MatrixCursor(columns)
            repeat(2) { cursor.newRow().add("one").add("one.m4a").add(size).add(1) }
            cursor.newRow().add("two").add("other.txt").add(null).add(null)
            cursor.extras = Bundle().apply { putInt(ContentResolver.EXTRA_TOTAL_COUNT, 3) }
            useCursor(cursor)
            return RecordingScanner(context).scan(tree).single()
        }
        val original = scan(1)
        val updated = scan(2)
        assertEquals(original.uri, updated.uri)
        assertTrue(original.key != updated.key)
    }

    @Test
    fun `oversized metadata is refused before it reaches WorkManager`() {
        val cursor = MatrixCursor(columns)
        cursor.newRow().add("one").add("a".repeat(512) + ".m4a").add(1).add(1)
        useCursor(cursor)
        assertFailsWith<RecordingScanLimitException> { RecordingScanner(context).scan(tree) }
    }

    private fun useCursor(cursor: Cursor?) {
        ShadowContentResolver.registerProviderInternal("recordings", object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = cursor
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                selectionArgs: Array<out String>?) = 0
        })
    }
}
