package cz.majkey.prepis

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val recording = Recording(Uri.parse("content://test/voice"), "sample.m4a", 100, 1)
    private val czech = TranscriptionProfile.LOCAL_CZECH
    private val english = czech.copy(language = TranscriptionLanguage.ENGLISH)
    private val cloud = TranscriptionProfile(TranscriptionModel.OPENAI_GPT_4O, TranscriptionLanguage.CZECH)

    @Test
    fun savedVersionDoesNotHideItsFailedRetry() {
        var saved = mapOf(czech to "Original text", english to "Previous translation")
        var jobs by mutableStateOf(emptyList<WorkInfo>())
        val tag = TranscriptionWorker.recordingTag(recording.key, english)
        withActivity { activity ->
            instrumentation.runOnMainSync {
                activity.setContent {
                    TranscriptScreen(
                        RecordingRow(recording, RecordingStatus.DONE, true), czech, emptySet(), jobs, emptyList(),
                        readSelection = { _, profile, _ ->
                            TranscriptSelection(saved.keys.toList(), profile, saved.getValue(profile))
                        },
                        onBack = {}, onRetranscribe = {},
                        onTranscribe = { requested ->
                            check(requested == english)
                            jobs = listOf(WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(tag)))
                        },
                    )
                }
            }
            awaitLabel("Original text")
            tap(R.string.menu)
            tap(R.string.transcribe_language)
            tap(R.string.language_english)
            awaitLabel("Previous translation")
            val error = "Retry could not finish"
            instrumentation.runOnMainSync {
                jobs = listOf(WorkInfo(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, setOf(tag),
                    outputData = workDataOf(TranscriptionWorker.KEY_ERROR to error)))
            }
            awaitLabel(error)
            awaitLabel("Previous translation")
            instrumentation.runOnMainSync {
                saved = saved + (english to "Replacement text")
                jobs = listOf(WorkInfo(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, setOf(tag)))
            }
            awaitLabel("Replacement text")
            assertTrue(root()?.label(error) == null)
        }
    }

    @Test
    fun browsingSavedVersionsKeepsTheUnfinishedRequestAndItsError() {
        val german = czech.copy(language = TranscriptionLanguage.GERMAN)
        val saved = mapOf(czech to "Original text", german to "German text")
        var jobs by mutableStateOf(emptyList<WorkInfo>())
        val tag = TranscriptionWorker.recordingTag(recording.key, english)
        withActivity { activity ->
            instrumentation.runOnMainSync {
                activity.setContent {
                    TranscriptScreen(
                        RecordingRow(recording, RecordingStatus.DONE, true), czech, emptySet(), jobs, emptyList(),
                        readSelection = { _, preferred, fallback ->
                            val visible = preferred.takeIf { it in saved } ?: fallback
                            TranscriptSelection(saved.keys.toList(), visible, saved.getValue(visible))
                        },
                        onBack = {}, onRetranscribe = {},
                        onTranscribe = { requested ->
                            check(requested == english)
                            jobs = listOf(WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(tag)))
                        },
                    )
                }
            }
            awaitLabel("Original text")
            tap(R.string.language_czech)
            tap(R.string.language_german)
            awaitLabel("German text")
            tap(R.string.menu)
            tap(R.string.transcribe_language)
            tap(R.string.language_english)
            awaitLabel(context.getString(R.string.language_english))
            awaitLabel("German text")
            tap(R.string.language_german)
            tap(R.string.language_czech)
            awaitLabel("Original text")
            val error = "English transcription failed"
            instrumentation.runOnMainSync {
                jobs = listOf(WorkInfo(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, setOf(tag),
                    outputData = workDataOf(TranscriptionWorker.KEY_ERROR to error)))
            }
            awaitLabel(error)
            awaitLabel("Original text")
        }
    }

    @Test
    fun blockedCloudWorkDoesNotDisplaceRunningLocalWork() {
        val running = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING,
            setOf(TranscriptionWorker.recordingTag(recording.key, czech)))
        val queued = WorkInfo(UUID.randomUUID(), WorkInfo.State.BLOCKED,
            setOf(CloudTranscriptionWorker.recordingTag(recording.key, cloud)))
        withActivity { activity ->
            instrumentation.runOnMainSync {
                activity.setContent {
                    TranscriptScreen(
                        RecordingRow(recording, RecordingStatus.TRANSCRIBING, true), czech, emptySet(),
                        listOf(running), listOf(queued),
                        readSelection = { _, _, _ -> TranscriptSelection(listOf(czech), czech, "Saved text") },
                        onBack = {}, onRetranscribe = {}, onTranscribe = {},
                    )
                }
            }
            awaitLabel("Saved text")
            awaitLabel(context.getString(R.string.cloud_in_progress,
                context.getString(czech.model.nameResource()) + " · " + context.getString(czech.language.nameResource())))
        }
    }

    @Test
    fun languageChoiceAloneCannotConfirmCloudUpload() {
        val requests = CopyOnWriteArrayList<TranscriptionProfile>()
        var current by mutableStateOf(recording)
        withActivity { activity ->
            instrumentation.runOnMainSync {
                activity.setContent {
                    TranscriptScreen(
                        RecordingRow(current, RecordingStatus.DONE, true), cloud, setOf(CloudProvider.OPENAI),
                        emptyList(), emptyList(),
                        readSelection = { _, _, _ -> TranscriptSelection(listOf(czech), czech, "Saved locally") },
                        onBack = {}, onRetranscribe = {}, onTranscribe = { requests.add(it) },
                    )
                }
            }
            fun chooseEnglish() {
                awaitLabel("Saved locally")
                tap(R.string.menu)
                tap(R.string.transcribe_language)
                tap(R.string.language_english)
                awaitLabel(context.getString(R.string.cloud_confirm_title))
                awaitLabel(current.name)
                awaitLabel(context.getString(cloud.model.nameResource()))
                awaitLabel(context.getString(R.string.language_english))
                assertTrue(requests.isEmpty())
            }
            chooseEnglish()
            tap(R.string.cancel)
            chooseEnglish()
            instrumentation.runOnMainSync { current = recording.copy(name = "Renamed.m4a") }
            awaitLabel("Renamed")
            assertTrue(root()?.label(context.getString(R.string.cloud_confirm_action)) == null)
            tap(R.string.menu)
            tap(R.string.cloud_transcription)
            tap(cloud.model.nameResource())
            awaitLabel(context.getString(R.string.cloud_confirm_title))
            awaitLabel(current.name)
            assertTrue(requests.isEmpty())
            tap(R.string.cancel)
            chooseEnglish()
            tap(R.string.cloud_confirm_action)
            instrumentation.waitForIdleSync()
            assertEquals(listOf(cloud.copy(language = TranscriptionLanguage.ENGLISH)), requests.toList())
        }
    }

    private fun withActivity(block: (MainActivity) -> Unit) {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        try {
            block(activity)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun root() = instrumentation.uiAutomation.rootInActiveWindow

    private fun tap(id: Int) {
        var node = awaitLabel(context.getString(id))
        while (!node.isClickable) node = checkNotNull(node.parent)
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun awaitLabel(value: String): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            root()?.label(value)?.let { return it }
            SystemClock.sleep(50)
        }
        throw AssertionError("Missing label: $value")
    }

    private fun AccessibilityNodeInfo.label(value: String): AccessibilityNodeInfo? {
        if (text?.toString()?.contains(value) == true || contentDescription?.toString() == value) return this
        for (i in 0 until childCount) getChild(i)?.label(value)?.let { return it }
        return null
    }
}
