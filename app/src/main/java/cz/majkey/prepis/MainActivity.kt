package cz.majkey.prepis

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TranscriberTheme {
                TranscriberApp(model)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        model.refresh()
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val folders = FolderStore(app)
    private val scanner = RecordingScanner(app)
    private val transcripts = TranscriptStore(app)
    private val admissions = TranscriptionAdmissions(app)
    private val queue = TranscriptionQueue(app)
    private val cloudQueue = CloudTranscriptionQueue(app)
    private val secrets = SecretStore(app)
    private val settings = TranscriptionSettingsStore(app)
    private val cloudSettingsMutex = Mutex()
    private val workManager = WorkManager.getInstance(app)
    private val recordings = MutableStateFlow<List<Recording>>(emptyList())
    private var refreshJob: Job? = null

    private val _folderUri = MutableStateFlow(folders.load())
    val folderUri: StateFlow<Uri?> = _folderUri.asStateFlow()

    private val _loading = MutableStateFlow(_folderUri.value != null)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _folderError = MutableStateFlow<String?>(null)
    val folderError: StateFlow<String?> = _folderError.asStateFlow()

    private val _configuredProviders = MutableStateFlow<Set<CloudProvider>>(emptySet())
    val configuredProviders: StateFlow<Set<CloudProvider>> = _configuredProviders.asStateFlow()

    private val _profile = MutableStateFlow(settings.load())
    val profile: StateFlow<TranscriptionProfile> = _profile.asStateFlow()

    private val _settingsMessage = MutableStateFlow<String?>(null)
    val settingsMessage: StateFlow<String?> = _settingsMessage.asStateFlow()

    private val _queueFull = MutableStateFlow(false)
    val queueFull: StateFlow<Boolean> = _queueFull.asStateFlow()

    private val _admissionError = MutableStateFlow<String?>(null)
    val admissionError: StateFlow<String?> = _admissionError.asStateFlow()

    private val _cloudConfirmation = MutableStateFlow<CloudConfirmation?>(null)
    val cloudConfirmation: StateFlow<CloudConfirmation?> = _cloudConfirmation.asStateFlow()

    val localWorkInfos: StateFlow<List<WorkInfo>> = workManager
        .getWorkInfosByTagFlow(TranscriptionWorker.GLOBAL_TAG)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val cloudWorkInfos: StateFlow<List<WorkInfo>> = workManager
        .getWorkInfosByTagFlow(CloudTranscriptionWorker.GLOBAL_TAG)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val rows: StateFlow<List<RecordingRow>> = combine(
        recordings,
        localWorkInfos,
        cloudWorkInfos,
        _profile,
        _configuredProviders,
    ) { files, localWork, cloudWork, profile, configured ->
        withContext(Dispatchers.IO) {
            files.recordingRows(localWork, cloudWork, profile, configured, transcripts)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun selectFolder(uri: Uri) {
        try {
            app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            _folderError.value = app.getString(R.string.folder_permission_failed)
            return
        }

        viewModelScope.launch {
            try {
                // Initialize before saving the first folder so a new installation needs no legacy baseline.
                withTranscriptionAdmission { admissions.initialize() }
                val previous = folders.load()
                if (previous != uri) {
                    queue.cancelAll()
                    cloudQueue.cancelAll()
                    folders.save(uri)
                    previous?.let {
                        runCatching {
                            app.contentResolver.releasePersistableUriPermission(
                                it,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                            )
                        }
                    }
                }
                _folderUri.value = uri
                _folderError.value = null
                refresh()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: TranscriptionAdmissionStorageException) {
                _admissionError.value = app.getString(R.string.admission_storage_failed)
            } catch (_: Exception) {
                _folderError.value = app.getString(R.string.folder_change_failed)
            }
        }
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _configuredProviders.value = withContext(Dispatchers.IO) {
                secrets.configuredProviders()
            }
            val uri = folders.load()
            _folderUri.value = uri
            if (uri == null) {
                dismissCloudConfirmation()
                recordings.value = emptyList()
                _loading.value = false
                return@launch
            }

            _loading.value = true
            _folderError.value = null
            try {
                val files = withContext(Dispatchers.IO) { scanner.scan(uri) }
                recordings.value = files
                _cloudConfirmation.value = _cloudConfirmation.value?.takeIf {
                    it.isCurrent(files, _configuredProviders.value)
                }
                reportQueueCapacity {
                    withTranscriptionAdmission { admissions.baseline(files) }
                    enqueueMissing(files)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: RecordingScanLimitException) {
                recordings.value = emptyList()
                _folderError.value = app.getString(R.string.folder_limit_exceeded, MAX_FOLDER_DOCUMENTS)
            } catch (_: SecurityException) {
                folders.clear()
                _folderUri.value = null
                recordings.value = emptyList()
                _folderError.value = app.getString(R.string.folder_permission_lost)
            } catch (_: Exception) {
                _folderError.value = app.getString(R.string.folder_read_failed)
            } finally {
                if (_folderError.value != null) dismissCloudConfirmation()
                _loading.value = false
            }
        }
    }

    fun enqueue(recording: Recording) {
        enqueue(recording, _profile.value)
    }

    fun enqueue(
        recording: Recording,
        profile: TranscriptionProfile,
    ) {
        viewModelScope.launch {
            reportQueueCapacity {
                if (profile.model.isLocal) {
                    queue.enqueue(recording, profile)
                } else {
                    _cloudConfirmation.value = CloudConfirmation(recording, profile).takeIf {
                        it.isCurrent(recordings.value, _configuredProviders.value)
                    }
                }
            }
        }
    }

    fun saveApiKey(provider: CloudProvider, key: String) {
        changeCloudSettings {
            _settingsMessage.value = try {
                secrets.put(provider, key)
                _configuredProviders.value = secrets.configuredProviders()
                if (_profile.value.model.provider == provider) withContext(Dispatchers.Main) { refresh() }
                app.getString(R.string.api_key_saved, app.getString(provider.nameResource()))
            } catch (_: IllegalArgumentException) {
                app.getString(R.string.api_key_invalid)
            } catch (_: Exception) {
                app.getString(R.string.api_key_save_failed)
            }
        }
    }

    fun removeApiKey(provider: CloudProvider) {
        changeCloudSettings {
            settings.revokeCloudConsent()
            cloudQueue.cancelAll()
            secrets.remove(provider)
            settings.save(TranscriptionProfile.DEFAULT)
            _profile.value = settings.load()
            _configuredProviders.value = secrets.configuredProviders()
            refresh()
            _settingsMessage.value = app.getString(
                R.string.api_key_removed,
                app.getString(provider.nameResource()),
            )
        }
    }

    fun saveProfile(profile: TranscriptionProfile) {
        require(profile.model.supports(profile.language)) { "The model does not support this language" }
        changeCloudSettings {
            settings.revokeCloudConsent()
            cloudQueue.cancelAll()
            profile.model.provider?.let(settings::allowCloud)
            settings.save(profile)
            _profile.value = profile
        }
    }

    fun confirmCloudTranscription(recording: Recording, profile: TranscriptionProfile) {
        _cloudConfirmation.value = null
        changeCloudSettings {
            reportQueueCapacity {
                if (profile.model.isLocal) {
                    queue.enqueue(recording, profile)
                } else {
                    cloudQueue.enqueue(recording, profile, userConfirmed = true)
                }
            }
        }
    }

    private suspend fun reportQueueCapacity(action: suspend () -> Unit) {
        try {
            action()
        } catch (_: TranscriptionQueueFullException) {
            _queueFull.value = true
        } catch (_: TranscriptionAdmissionLimitException) {
            _admissionError.value = app.getString(R.string.admission_limit_reached, MAX_FOLDER_DOCUMENTS)
        } catch (_: TranscriptionAdmissionStorageException) {
            _admissionError.value = app.getString(R.string.admission_storage_failed)
        }
    }

    fun dismissAdmissionError() {
        _admissionError.value = null
    }

    fun dismissCloudConfirmation() {
        _cloudConfirmation.value = null
    }

    fun dismissQueueFull() {
        _queueFull.value = false
    }

    private fun changeCloudSettings(action: suspend () -> Unit) = viewModelScope.launch {
        cloudSettingsMutex.withLock { withContext(Dispatchers.IO) { action() } }
    }

    fun clearSettingsMessage() {
        _settingsMessage.value = null
    }

    internal suspend fun readSelection(
        key: String,
        preferred: TranscriptionProfile,
        default: TranscriptionProfile,
    ): TranscriptSelection? = withContext(Dispatchers.IO) {
        transcripts.readSelection(key, preferred, default)
    }

    private suspend fun enqueueMissing(files: List<Recording>) {
        val profile = _profile.value
        if (profile.model.isLocal) {
            queue.enqueueMissing(files, profile)
        } else if (profile.model.provider in _configuredProviders.value) {
            cloudQueue.enqueueMissing(files, profile)
        }
    }

}

internal const val ENQUEUED_TAG_PREFIX = "enqueued-"

internal fun List<WorkInfo>.latestFinished(): WorkInfo? = asReversed().filter { it.state.isFinished }
    .maxByOrNull { info ->
        info.tags.firstOrNull { it.startsWith(ENQUEUED_TAG_PREFIX) }
            ?.removePrefix(ENQUEUED_TAG_PREFIX)?.toLongOrNull() ?: 0L
    }

private fun TranscriptionProfile.workTag(key: String) = if (model.isLocal) {
    TranscriptionWorker.recordingTag(key, this)
} else {
    CloudTranscriptionWorker.recordingTag(key, this)
}

internal fun Recording.workForAllProfiles(local: List<WorkInfo>, cloud: List<WorkInfo>): List<WorkInfo> {
    if (local.isEmpty() && cloud.isEmpty()) return emptyList()
    val tags = TranscriptionProfile.ALL.mapTo(hashSetOf()) { it.workTag(key) }
    return (local.asSequence() + cloud.asSequence()).filter { it.tags.any(tags::contains) }.toList()
}

internal fun List<Recording>.recordingRows(
    localWork: List<WorkInfo>,
    cloudWork: List<WorkInfo>,
    profile: TranscriptionProfile,
    configured: Set<CloudProvider>,
    transcripts: TranscriptStore,
): List<RecordingRow> {
    if (isEmpty()) return emptyList()
    val work = if (profile.model.isLocal) localWork else cloudWork
    // Keep retries in WorkManager order. Its other tags are shared across many recordings.
    val byTag = if (work.isEmpty()) emptyMap() else associate { profile.workTag(it.key) to mutableListOf<WorkInfo>() }
    for (job in work) {
        for (tag in job.tags) byTag[tag]?.add(job)
    }
    val saved = transcripts.keysWithTranscripts(profile)
    return map { recording ->
        val tagged = if (byTag.isEmpty()) emptyList() else byTag.getValue(profile.workTag(recording.key))
        recording.toRow(
            tagged, profile, configured,
            hasTranscript = saved?.all?.contains(recording.key) == true,
            hasProfileTranscript = saved?.selected?.contains(recording.key) ?: transcripts.exists(recording.key, profile),
        )
    }
}

private fun List<WorkInfo>.activeWork(): WorkInfo? =
    lastOrNull { it.state == WorkInfo.State.RUNNING }
        ?: lastOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

internal fun Recording.toRow(
    tagged: List<WorkInfo>,
    profile: TranscriptionProfile,
    configured: Set<CloudProvider>,
    hasTranscript: Boolean,
    hasProfileTranscript: Boolean,
): RecordingRow {
    val hasSavedTranscript = hasTranscript || hasProfileTranscript
    val provider = profile.model.provider
    val active = tagged.activeWork()
    if (active != null) {
        return RecordingRow(
            this,
            when {
                !profile.model.isLocal && active.state == WorkInfo.State.RUNNING ->
                    RecordingStatus.TRANSCRIBING
                profile.model.isLocal -> when (active.progress.getString(TranscriptionWorker.KEY_PHASE)) {
                    TranscriptionWorker.PHASE_MODEL -> RecordingStatus.MODEL
                    TranscriptionWorker.PHASE_TRANSCRIBING -> RecordingStatus.TRANSCRIBING
                    else -> RecordingStatus.WAITING
                }
                else -> RecordingStatus.WAITING
            },
            hasSavedTranscript,
        )
    }

    val error = tagged.latestFinished()?.outputData?.getString(TranscriptionWorker.KEY_ERROR)
    return RecordingRow(
        this,
        when {
            error != null && hasSavedTranscript -> RecordingStatus.ERROR_WITH_TRANSCRIPT
            error != null -> RecordingStatus.ERROR
            hasProfileTranscript -> RecordingStatus.DONE
            provider != null && provider !in configured -> RecordingStatus.SETUP
            else -> RecordingStatus.NOT_QUEUED
        },
        hasSavedTranscript,
    )
}

data class RecordingRow(
    val recording: Recording,
    val status: RecordingStatus,
    val hasTranscript: Boolean = false,
)

data class CloudConfirmation(val recording: Recording, val profile: TranscriptionProfile) {
    // A rename leaves the recording key unchanged but changes the filename sent to the provider.
    internal fun isCurrent(files: List<Recording>, configured: Set<CloudProvider>): Boolean =
        profile.model.provider in configured && recording in files
}

enum class RecordingStatus {
    WAITING,
    NOT_QUEUED,
    MODEL,
    TRANSCRIBING,
    DONE,
    ERROR,
    ERROR_WITH_TRANSCRIPT,
    SETUP,
}

@Composable
private fun TranscriberApp(model: MainViewModel) {
    val folderUri by model.folderUri.collectAsState()
    val loading by model.loading.collectAsState()
    val folderError by model.folderError.collectAsState()
    val rows by model.rows.collectAsState()
    val configuredProviders by model.configuredProviders.collectAsState()
    val profile by model.profile.collectAsState()
    val localWorkInfos by model.localWorkInfos.collectAsState()
    val cloudWorkInfos by model.cloudWorkInfos.collectAsState()
    val settingsMessage by model.settingsMessage.collectAsState()
    val queueFull by model.queueFull.collectAsState()
    val admissionError by model.admissionError.collectAsState()
    val cloudConfirmation by model.cloudConfirmation.collectAsState()
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val selected = rows.firstOrNull { it.recording.key == selectedKey }
    val picker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        uri?.let(model::selectFolder)
    }

    when {
        settingsOpen -> SettingsScreen(
            profile = profile,
            configuredProviders = configuredProviders,
            message = settingsMessage,
            onBack = {
                model.clearSettingsMessage()
                model.refresh()
                settingsOpen = false
            },
            onProfile = model::saveProfile,
            onSave = model::saveApiKey,
            onRemove = model::removeApiKey,
        )

        selected != null -> TranscriptScreen(
            row = selected,
            selectedProfile = profile,
            configuredProviders = configuredProviders,
            localWorkInfos = localWorkInfos,
            cloudWorkInfos = cloudWorkInfos,
            readSelection = model::readSelection,
            onBack = { selectedKey = null },
            onRetranscribe = {
                model.enqueue(selected.recording)
                selectedKey = null
            },
            onTranscribe = { selectedProfile ->
                model.confirmCloudTranscription(selected.recording, selectedProfile)
            },
        )

        folderUri == null -> FolderScreen(
            message = folderError,
            onPickFolder = { picker.launch(null) },
        )

        else -> RecordingListScreen(
            rows = rows,
            loading = loading,
            error = folderError,
            onPickFolder = { picker.launch(folderUri) },
            onAdvancedSettings = { settingsOpen = true },
            onRetry = model::refresh,
            onRecording = { row ->
                if (row.hasTranscript) {
                    selectedKey = row.recording.key
                } else if (row.status == RecordingStatus.SETUP) {
                    settingsOpen = true
                } else {
                    model.enqueue(row.recording)
                }
            },
        )
    }
    if (queueFull) {
        AlertDialog(
            onDismissRequest = model::dismissQueueFull,
            title = { Text(stringResource(R.string.queue_full_title)) },
            text = { Text(stringResource(R.string.queue_full_message, MAX_FOLDER_DOCUMENTS)) },
            confirmButton = {
                TextButton(onClick = model::dismissQueueFull) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }
    admissionError?.let { message ->
        AlertDialog(
            onDismissRequest = model::dismissAdmissionError,
            title = { Text(stringResource(R.string.admission_error_title)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = model::dismissAdmissionError) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
    cloudConfirmation?.let { confirmation ->
        ConfirmUpload(confirmation, model::dismissCloudConfirmation) {
            if (model.cloudConfirmation.value == confirmation) {
                model.confirmCloudTranscription(confirmation.recording, confirmation.profile)
            }
        }
    }
}

@Composable
private fun ConfirmUpload(confirmation: CloudConfirmation, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cloud_confirm_title)) },
        text = {
            Text(
                stringResource(R.string.cloud_confirm_body, confirmation.recording.name, sourceName(confirmation.profile)),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.cloud_confirm_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun FolderScreen(message: String?, onPickFolder: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.choose_folder_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                message ?: stringResource(R.string.choose_folder_description),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Button(onClick = onPickFolder) {
                Text(stringResource(R.string.choose_folder_action))
            }
            PrivacyLink()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordingListScreen(
    rows: List<RecordingRow>,
    loading: Boolean,
    error: String?,
    onPickFolder: () -> Unit,
    onAdvancedSettings: () -> Unit,
    onRetry: () -> Unit,
    onRecording: (RecordingRow) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val menuDescription = stringResource(R.string.menu)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.semantics {
                            contentDescription = menuDescription
                        },
                    ) {
                        Text("⋮", fontSize = 28.sp)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.change_folder)) },
                            onClick = {
                                menuOpen = false
                                onPickFolder()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.advanced_settings)) },
                            onClick = {
                                menuOpen = false
                                onAdvancedSettings()
                            },
                        )
                    }
                },
            )
        },
    ) { padding ->
        when {
            loading -> CenteredProgress(padding)
            error != null -> CenteredMessage(error, stringResource(R.string.try_again), padding, onRetry)
            rows.isEmpty() -> CenteredMessage(stringResource(R.string.empty_folder), null, padding, null)
            else -> LazyColumn(contentPadding = padding) {
                items(rows, key = { it.recording.key }) { row ->
                    RecordingItem(row, onRecording)
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun RecordingItem(row: RecordingRow, onRecording: (RecordingRow) -> Unit) {
    val unknownDate = stringResource(R.string.unknown_date)
    val date = remember(row.recording.lastModified, unknownDate) {
        if (row.recording.lastModified > 0) {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(row.recording.lastModified))
        } else {
            unknownDate
        }
    }
    val status = statusText(row.status)
    val description = stringResource(
        R.string.recording_description,
        row.recording.name,
        date,
        status,
    )
    ListItem(
        headlineContent = {
            Text(
                row.recording.displayName(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = { Text("$date · $status") },
        trailingContent = {
            when (row.status) {
                RecordingStatus.MODEL, RecordingStatus.TRANSCRIBING ->
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                RecordingStatus.DONE -> Text("✓", style = MaterialTheme.typography.titleLarge)
                RecordingStatus.ERROR,
                RecordingStatus.ERROR_WITH_TRANSCRIPT,
                -> Text("!", style = MaterialTheme.typography.titleLarge)
                RecordingStatus.WAITING -> Text("…", style = MaterialTheme.typography.titleLarge)
                RecordingStatus.NOT_QUEUED -> Text("▷", style = MaterialTheme.typography.titleLarge)
                RecordingStatus.SETUP -> Text("⚙", style = MaterialTheme.typography.titleLarge)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onRecording(row) }
            .semantics {
                contentDescription = description
            },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TranscriptScreen(
    row: RecordingRow,
    selectedProfile: TranscriptionProfile,
    configuredProviders: Set<CloudProvider>,
    localWorkInfos: List<WorkInfo>,
    cloudWorkInfos: List<WorkInfo>,
    readSelection: suspend (String, TranscriptionProfile, TranscriptionProfile) -> TranscriptSelection?,
    onBack: () -> Unit,
    onRetranscribe: () -> Unit,
    onTranscribe: (TranscriptionProfile) -> Unit,
) {
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var languageDialogOpen by remember(row.recording, selectedProfile, configuredProviders) { mutableStateOf(false) }
    var cloudDialogOpen by remember(row.recording, selectedProfile, configuredProviders) { mutableStateOf(false) }
    var pendingUpload by remember(row.recording, selectedProfile, configuredProviders) {
        mutableStateOf<CloudConfirmation?>(null)
    }
    var selection by remember(row.recording.key) { mutableStateOf<TranscriptSelection?>(null) }
    // Browsing another saved version must not discard the result or error of a pending request.
    var browsedId by rememberSaveable(row.recording.key) { mutableStateOf(selectedProfile.id) }
    var requestedId by rememberSaveable(row.recording.key) { mutableStateOf<String?>(null) }
    var followRequest by rememberSaveable(row.recording.key) { mutableStateOf(false) }
    val browsed = remember(browsedId, selectedProfile) {
        TranscriptionProfile.ALL.firstOrNull { it.id == browsedId } ?: selectedProfile
    }
    val requestedProfile = remember(requestedId, browsed) {
        TranscriptionProfile.ALL.firstOrNull { it.id == requestedId } ?: browsed
    }
    fun request(profile: TranscriptionProfile) {
        browsedId = selection?.profile?.id ?: browsedId
        requestedId = profile.id
        followRequest = true
        onTranscribe(profile)
    }
    var loaded by remember(row.recording.key) { mutableStateOf(false) }
    val backDescription = stringResource(R.string.back)
    val menuDescription = stringResource(R.string.menu)
    val relevantWork = remember(row.recording.key, localWorkInfos, cloudWorkInfos) {
        row.recording.workForAllProfiles(localWorkInfos, cloudWorkInfos)
    }
    val activeProfile = relevantWork.activeWork()?.let { info ->
        TranscriptionProfile.ALL.firstOrNull { profile ->
            profile.workTag(row.recording.key) in info.tags
        }
    }
    val requestedError = requestedProfile.let { profile ->
        val tag = profile.workTag(row.recording.key)
        relevantWork.filter { tag in it.tags }.latestFinished()?.outputData?.getString(
            if (profile.model.isLocal) {
                TranscriptionWorker.KEY_ERROR
            } else {
                CloudTranscriptionWorker.KEY_ERROR
            },
        )
    }

    val preferred = if (followRequest) requestedProfile else browsed
    LaunchedEffect(row.recording.key, relevantWork, preferred, browsed) {
        selection = try {
            readSelection(row.recording.key, preferred, browsed)
        } catch (_: IOException) {
            null
        }
        loaded = true
    }
    val displayed = selection
    val transcript = displayed?.text
    val languageOptions = TranscriptionLanguage.entries
        .filter(selectedProfile.model::supports)
        .filterNot { it == selectedProfile.language }
    val selectedModelConfigured = selectedProfile.model.isLocal ||
        selectedProfile.model.provider in configuredProviders

    pendingUpload?.let { pending ->
        ConfirmUpload(pending, onDismiss = { pendingUpload = null }) {
            pendingUpload = null
            request(pending.profile)
        }
    }
    if (languageDialogOpen) {
        AlertDialog(
            onDismissRequest = { languageDialogOpen = false },
            title = { Text(stringResource(R.string.choose_transcription_language)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    languageOptions.forEach { language ->
                        TextButton(
                            onClick = {
                                val profile = selectedProfile.copy(language = language)
                                languageDialogOpen = false
                                if (profile.model.isLocal) {
                                    request(profile)
                                } else {
                                    pendingUpload = CloudConfirmation(row.recording, profile)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(language.nameResource()))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { languageDialogOpen = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (cloudDialogOpen) {
        AlertDialog(
            onDismissRequest = { cloudDialogOpen = false },
            title = { Text(stringResource(R.string.cloud_transcription)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.cloud_upload_notice))
                    Spacer(Modifier.height(8.dp))
                    TranscriptionModel.entries.filter { model ->
                        model.provider in configuredProviders
                    }.forEach { model ->
                        val language = selectedProfile.language.takeIf(model::supports)
                            ?: TranscriptionLanguage.AUTO
                        val profile = TranscriptionProfile(model, language)
                        TextButton(
                            onClick = {
                                cloudDialogOpen = false
                                pendingUpload = CloudConfirmation(row.recording, profile)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(sourceName(profile))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { cloudDialogOpen = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.semantics { contentDescription = backDescription },
                    ) {
                        Text("‹", fontSize = 36.sp)
                    }
                },
                title = {
                    Text(
                        row.recording.displayName(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.semantics { contentDescription = menuDescription },
                    ) {
                        Text("⋮", fontSize = 28.sp)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.copy_text)) },
                            enabled = transcript != null,
                            onClick = {
                                menuOpen = false
                                copyTranscript(context, transcript.orEmpty())
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.transcribe_again)) },
                            onClick = {
                                menuOpen = false
                                onRetranscribe()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.transcribe_language)) },
                            enabled = selectedModelConfigured && activeProfile == null &&
                                languageOptions.isNotEmpty(),
                            onClick = {
                                menuOpen = false
                                languageDialogOpen = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.cloud_transcription)) },
                            enabled = configuredProviders.isNotEmpty() && activeProfile == null,
                            onClick = {
                                menuOpen = false
                                cloudDialogOpen = true
                            },
                        )
                    }
                },
            )
        },
    ) { padding ->
        when {
            !loaded -> CenteredProgress(padding)
            displayed == null -> CenteredMessage(
                stringResource(R.string.transcript_read_failed),
                stringResource(R.string.back),
                padding,
                onBack,
            )
            else -> Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                if (displayed.available.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.source), style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.weight(1f))
                        Box {
                            TextButton(onClick = { sourceMenuOpen = true }) {
                                Text(sourceName(displayed.profile))
                            }
                            DropdownMenu(
                                expanded = sourceMenuOpen,
                                onDismissRequest = { sourceMenuOpen = false },
                            ) {
                                displayed.available.forEach { profile ->
                                    DropdownMenuItem(
                                        text = { Text(sourceName(profile)) },
                                        onClick = {
                                            browsedId = profile.id
                                            followRequest = false
                                            sourceMenuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                if (activeProfile != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        stringResource(
                            R.string.cloud_in_progress,
                            sourceName(activeProfile),
                        ),
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (requestedError != null) {
                    Text(
                        if (requestedProfile == displayed.profile) requestedError
                        else sourceName(requestedProfile) + "\n" + requestedError,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayed.text,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp),
                    )
                }
            }
        }
    }
}

@Composable
private fun sourceName(profile: TranscriptionProfile): String =
    "${stringResource(profile.model.nameResource())} · " +
        stringResource(profile.language.nameResource())

@Composable
private fun CenteredProgress(padding: PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun CenteredMessage(
    message: String,
    action: String?,
    padding: PaddingValues,
    onAction: (() -> Unit)?,
) {
    Box(Modifier.fillMaxSize().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            if (action != null && onAction != null) {
                Spacer(Modifier.height(16.dp))
                Button(onClick = onAction) { Text(action) }
            }
        }
    }
}

@Composable
private fun statusText(status: RecordingStatus): String = stringResource(
    when (status) {
        RecordingStatus.WAITING -> R.string.status_waiting
        RecordingStatus.NOT_QUEUED -> R.string.status_not_queued
        RecordingStatus.MODEL -> R.string.status_model
        RecordingStatus.TRANSCRIBING -> R.string.status_transcribing
        RecordingStatus.DONE -> R.string.status_done
        RecordingStatus.ERROR -> R.string.status_error
        RecordingStatus.ERROR_WITH_TRANSCRIPT -> R.string.status_error_existing
        RecordingStatus.SETUP -> R.string.status_setup
    },
)

private fun copyTranscript(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.transcript), text))
    Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
}

private fun Recording.displayName(): String = if (isM4a(name)) name.dropLast(4) else name

@Composable
private fun TranscriberTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}
