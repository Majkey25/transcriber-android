package cz.majkey.prepis

import android.content.Context
import android.net.Uri
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TranscriptionRetryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val recording = Recording(Uri.parse("content://test/audio"), "test.m4a", 1, 1)

    @Before
    fun queueWithFailingWorkers() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): Worker =
                    object : Worker(appContext, workerParameters) {
                        override fun doWork(): Result = Result.success(workDataOf(TranscriptionWorker.KEY_ERROR to "Retry failed"))
                    }
            }).build())
    }

    @After
    fun closeQueue() { WorkManagerTestInitHelper.closeWorkDatabase() }

    @Test
    fun `local and cloud failed retries keep the saved transcript readable`() = runBlocking {
        val store = TranscriptStore(context)
        val profiles = listOf(TranscriptionProfile.LOCAL_CZECH,
            TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH))
        for (profile in profiles) {
            val name = legacyTranscriptFileName(recording.key, profile) ?: transcriptFileName(recording.key, profile)
            val original = context.filesDir.resolve("transcripts/$name")
            check(original.parentFile!!.mkdirs() || original.parentFile!!.isDirectory)
            val bytes = "Původní přepis.\n".toByteArray(Charsets.UTF_8)
            original.writeBytes(bytes)
            if (profile.model.isLocal) {
                TranscriptionQueue(context).enqueue(recording, profile)
            } else {
                CloudTranscriptionQueue(context).enqueue(recording, profile, userConfirmed = true)
            }
            assertContentEquals(bytes, original.readBytes())
            assertEquals(String(bytes, Charsets.UTF_8), store.read(recording.key, profile))
            val tag = if (profile.model.isLocal) TranscriptionWorker.recordingTag(recording.key, profile)
                else CloudTranscriptionWorker.recordingTag(recording.key, profile)
            val work = WorkManager.getInstance(context).getWorkInfosByTag(tag).get()
            assertTrue(work.isNotEmpty())
            if (!profile.model.isLocal) {
                WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(work.single().id)
            }
            val finished = WorkManager.getInstance(context).getWorkInfosByTag(tag).get()
            assertEquals(RecordingStatus.ERROR_WITH_TRANSCRIPT, row(profile, finished).status)

            assertFailsWith<IllegalArgumentException> { store.write(recording.key, " ", profile) }
            assertContentEquals(bytes, original.readBytes())
            store.write(recording.key, "Replacement succeeded.", profile)
            assertEquals("Replacement succeeded.", store.read(recording.key, profile))
        }
    }

    @Test
    fun `retry progress and failure take priority over saved text and setup`() {
        for (profile in listOf(TranscriptionProfile.LOCAL_CZECH,
            TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH))) {
            var enqueued = 0L
            fun work(state: WorkInfo.State, error: String? = null, phase: String? = null): WorkInfo = WorkInfo(
                id = UUID.randomUUID(), state = state,
                tags = setOf(if (profile.model.isLocal) TranscriptionWorker.recordingTag(recording.key, profile)
                    else CloudTranscriptionWorker.recordingTag(recording.key, profile), "$ENQUEUED_TAG_PREFIX${++enqueued}"),
                outputData = if (error == null) Data.EMPTY else workDataOf(TranscriptionWorker.KEY_ERROR to error),
                progress = if (phase == null) Data.EMPTY else workDataOf(TranscriptionWorker.KEY_PHASE to phase),
            )
            val failed = work(WorkInfo.State.SUCCEEDED, "Retry failed")
            assertEquals(RecordingStatus.WAITING, row(profile, listOf(failed, work(WorkInfo.State.ENQUEUED))).status)
            assertEquals(RecordingStatus.TRANSCRIBING, row(profile,
                listOf(failed, work(WorkInfo.State.RUNNING, phase = TranscriptionWorker.PHASE_TRANSCRIBING))).status)
            assertEquals(RecordingStatus.ERROR_WITH_TRANSCRIPT, row(profile, listOf(failed)).status)
            assertEquals(RecordingStatus.DONE, row(profile, listOf(failed, work(WorkInfo.State.SUCCEEDED))).status)
            assertEquals(RecordingStatus.DONE, row(profile, listOf(failed, work(WorkInfo.State.CANCELLED))).status)
            assertEquals(RecordingStatus.DONE, row(profile, listOf(work(WorkInfo.State.SUCCEEDED), failed)).status)
            assertEquals(RecordingStatus.DONE, row(profile, emptyList()).status)
            assertTrue(recording.toRow(emptyList(), profile, emptySet(), false, true).hasTranscript)
        }
    }

    @Test
    fun `a pending upload needs the same file including its name and a configured provider`() {
        val profile = TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH)
        val confirmation = CloudConfirmation(recording, profile)
        val providers = setOf(CloudProvider.OPENAI)
        val renamed = recording.copy(name = "changed.m4a")
        assertEquals(recording.key, renamed.key)
        assertTrue(confirmation.isCurrent(listOf(recording.copy()), providers))
        assertFalse(confirmation.isCurrent(listOf(renamed), providers))
        assertFalse(confirmation.isCurrent(emptyList(), providers))
        assertFalse(confirmation.isCurrent(listOf(recording), emptySet()))
    }

    @Test
    fun `folder rows and detail isolate the recording while preserving retries across profiles`() {
        val other = Recording(Uri.parse("content://test/other"), "other.m4a", 1, 1)
        val local = TranscriptionProfile.LOCAL_CZECH
        val cloud = TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH)
        val store = TranscriptStore(context)
        store.write(other.key, "Saved version", local)
        val shared = TranscriptionWorker.GLOBAL_TAG
        val tag = TranscriptionWorker.recordingTag(recording.key, local)
        val queued = WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, setOf(shared, tag))
        val running = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(shared, tag),
            progress = workDataOf(TranscriptionWorker.KEY_PHASE to TranscriptionWorker.PHASE_MODEL))
        val otherLanguage = WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, setOf(shared,
            TranscriptionWorker.recordingTag(other.key, TranscriptionProfile.DEFAULT)))
        val uploading = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(
            CloudTranscriptionWorker.recordingTag(other.key, cloud)))
        val jobs = listOf(running, otherLanguage, queued)
        val uploads = listOf(uploading)
        val files = listOf(other, recording)
        val localRows = files.recordingRows(jobs, uploads, local, emptySet(), store)
        assertEquals(listOf(RecordingStatus.DONE, RecordingStatus.MODEL), localRows.map { it.status })
        val cloudRows = files.recordingRows(jobs, uploads, cloud, emptySet(), store)
        assertEquals(listOf(RecordingStatus.TRANSCRIBING, RecordingStatus.SETUP), cloudRows.map { it.status })
        assertTrue(cloudRows.first().hasTranscript)
        assertEquals(listOf(otherLanguage, uploading), other.workForAllProfiles(jobs, uploads))
        assertEquals(listOf(running, queued), recording.workForAllProfiles(jobs, uploads))
    }

    private fun row(profile: TranscriptionProfile, work: List<WorkInfo>): RecordingRow = recording.toRow(
        tagged = work, profile = profile, configured = emptySet(),
        hasTranscript = true, hasProfileTranscript = true,
    )
}
