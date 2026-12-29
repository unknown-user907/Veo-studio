package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.R
import com.example.data.AiDirectorService
import com.example.data.AspectRatioOption
import com.example.data.CAMERA_PRESETS
import com.example.data.CREDIT_COST_PER_VIDEO
import com.example.data.GenerationMode
import com.example.data.MediaAttachment
import com.example.data.MediaFrameExtractor
import com.example.data.ProjectStatus
import com.example.data.REFILL_INTERVAL_MS
import com.example.data.ResolutionOption
import com.example.data.STARTING_CREDITS
import com.example.data.STYLE_PRESETS
import com.example.data.StudioRepository
import com.example.data.UserProfile
import com.example.data.VideoProject
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "StudioViewModel"
private const val STOP_TIMEOUT_MS = 5000L

sealed interface StreamState<out T> {
    data object Loading : StreamState<Nothing>
    data class Success<T>(val data: T) : StreamState<T>
    data class Error(val message: String) : StreamState<Nothing>
}

sealed interface GenerationState {
    data object Idle : GenerationState
    data class Running(val stepLabel: String, val streamedChars: Int = 0) : GenerationState
    data class Success(val project: VideoProject) : GenerationState
    data class Error(val message: String) : GenerationState
}

sealed interface KeyframeState {
    data object Idle : KeyframeState
    data object Generating : KeyframeState
    data class Ready(val bitmap: Bitmap) : KeyframeState
    data class Error(val message: String) : KeyframeState
}

data class StudioComposerState(
    val mode: GenerationMode = GenerationMode.TEXT_TO_VIDEO,
    val prompt: String = "",
    val aspectRatio: AspectRatioOption = AspectRatioOption.LANDSCAPE,
    val resolution: ResolutionOption = ResolutionOption.FHD_1080,
    val durationSeconds: Long = 8L,
    val stylePreset: String = STYLE_PRESETS.first(),
    val cameraPreset: String = CAMERA_PRESETS.first(),
    val audioEnabled: Boolean = true,
    val attachedMedia: MediaAttachment? = null,
    val isLoadingMedia: Boolean = false,
    val mediaError: String? = null,
)

class StudioViewModel(
    private val repository: StudioRepository,
    private val aiDirector: AiDirectorService,
    private val currentUserId: String,
    private val userDisplayName: String,
    private val userEmail: String,
) : ViewModel() {

    private val _composer = MutableStateFlow(StudioComposerState())
    val composer: StateFlow<StudioComposerState> = _composer.asStateFlow()

    private val _generationState = MutableStateFlow<GenerationState>(GenerationState.Idle)
    val generationState: StateFlow<GenerationState> = _generationState.asStateFlow()

    private val _keyframeState = MutableStateFlow<KeyframeState>(KeyframeState.Idle)
    val keyframeState: StateFlow<KeyframeState> = _keyframeState.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    // In-memory cache of generated keyframe bitmaps keyed by projectId for this session
    private val _projectKeyframes = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val projectKeyframes: StateFlow<Map<String, Bitmap>> = _projectKeyframes.asStateFlow()

    val profileState: StateFlow<StreamState<UserProfile>> = repository.observeUserProfile(currentUserId)
        .map<UserProfile?, StreamState<UserProfile>> { profile ->
            StreamState.Success(
                profile ?: UserProfile(
                    userId = currentUserId,
                    displayName = userDisplayName,
                    email = userEmail,
                    credits = STARTING_CREDITS,
                    costPerVideo = CREDIT_COST_PER_VIDEO,
                    totalGenerated = 0L,
                ),
            )
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val root = firestoreError ?: error
            Log.w(TAG, "Failed observing user profile", root)
            emit(StreamState.Error(root.message ?: "Profil ma'lumotlarini olishda xato."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = StreamState.Loading,
        )

    val projectsState: StateFlow<StreamState<List<VideoProject>>> = repository.observeProjects(currentUserId)
        .map<List<VideoProject>, StreamState<List<VideoProject>>> { StreamState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val root = firestoreError ?: error
            Log.w(TAG, "Failed observing projects", root)
            emit(StreamState.Error(root.message ?: "Loyihalar tarixini yuklashda xato."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = StreamState.Loading,
        )

    // Live countdown in ms until the 2-hour credit refill when credits < 5000
    private val _refillRemainingMs = MutableStateFlow<Long?>(null)
    val refillRemainingMs: StateFlow<Long?> = _refillRemainingMs.asStateFlow()

    private var lastRefillAttemptAnchorMs: Long = -1L

    init {
        viewModelScope.launch {
            val result = repository.ensureUserProfile(userDisplayName, userEmail)
            result.onFailure { err ->
                Log.w(TAG, "ensureUserProfile failed", err)
                _toastMessage.value = err.localizedMessage ?: "Profil yaratishda xatolik."
            }
        }
        viewModelScope.launch {
            while (true) {
                val profile = (profileState.value as? StreamState.Success)?.data
                if (profile != null && profile.credits < STARTING_CREDITS) {
                    val anchorMs = (profile.lastRefillAt ?: profile.createdAt)?.toDate()?.time
                    if (anchorMs != null) {
                        val remaining = (REFILL_INTERVAL_MS - (System.currentTimeMillis() - anchorMs))
                            .coerceAtLeast(0L)
                        _refillRemainingMs.value = remaining
                        if (remaining == 0L && lastRefillAttemptAnchorMs != anchorMs) {
                            lastRefillAttemptAnchorMs = anchorMs
                            val refillRes = repository.refillCreditsIfDue(profile)
                            refillRes.onSuccess { refilled ->
                                if (refilled) {
                                    _toastMessage.value = "Kredit balansingiz 5 000 ga tiklandi!"
                                }
                            }.onFailure { err ->
                                Log.w(TAG, "Auto-refill failed", err)
                            }
                        }
                    } else {
                        _refillRemainingMs.value = null
                    }
                } else {
                    _refillRemainingMs.value = null
                    lastRefillAttemptAnchorMs = -1L
                }
                delay(1000L)
            }
        }
    }

    fun selectMode(mode: GenerationMode) {
        _composer.update { current ->
            val keepMedia = when {
                mode == GenerationMode.TEXT_TO_VIDEO -> null
                mode == GenerationMode.IMAGE_TO_VIDEO && current.attachedMedia?.isVideo == true -> null
                mode == GenerationMode.VIDEO_TO_VIDEO && current.attachedMedia?.isVideo == false -> null
                else -> current.attachedMedia
            }
            current.copy(mode = mode, attachedMedia = keepMedia, mediaError = null)
        }
    }

    fun updatePrompt(prompt: String) {
        _composer.update { it.copy(prompt = prompt.take(2000)) }
    }

    fun updateAspectRatio(ratio: AspectRatioOption) {
        _composer.update { it.copy(aspectRatio = ratio) }
    }

    fun updateResolution(resolution: ResolutionOption) {
        _composer.update { it.copy(resolution = resolution) }
    }

    fun updateDuration(seconds: Long) {
        _composer.update { it.copy(durationSeconds = seconds) }
    }

    fun updateStylePreset(style: String) {
        _composer.update { it.copy(stylePreset = style) }
    }

    fun updateCameraPreset(camera: String) {
        _composer.update { it.copy(cameraPreset = camera) }
    }

    fun toggleAudio(enabled: Boolean) {
        _composer.update { it.copy(audioEnabled = enabled) }
    }

    fun clearMedia() {
        _composer.update { it.copy(attachedMedia = null, mediaError = null) }
    }

    fun attachImage(context: Context, uri: Uri) {
        viewModelScope.launch {
            _composer.update { it.copy(isLoadingMedia = true, mediaError = null) }
            try {
                val attachment = MediaFrameExtractor.loadImageAttachment(context.applicationContext, uri)
                _composer.update {
                    it.copy(
                        mode = GenerationMode.IMAGE_TO_VIDEO,
                        attachedMedia = attachment,
                        isLoadingMedia = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Image load failed", e)
                _composer.update {
                    it.copy(
                        isLoadingMedia = false,
                        mediaError = e.localizedMessage ?: "Rasmni yuklab bo'lmadi.",
                    )
                }
            }
        }
    }

    fun attachVideo(context: Context, uri: Uri) {
        viewModelScope.launch {
            _composer.update { it.copy(isLoadingMedia = true, mediaError = null) }
            try {
                val attachment = MediaFrameExtractor.loadVideoAttachment(context.applicationContext, uri)
                _composer.update {
                    it.copy(
                        mode = GenerationMode.VIDEO_TO_VIDEO,
                        attachedMedia = attachment,
                        isLoadingMedia = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Video frame extraction failed", e)
                _composer.update {
                    it.copy(
                        isLoadingMedia = false,
                        mediaError = e.localizedMessage ?: "Videodan kadr ajratib bo'lmadi.",
                    )
                }
            }
        }
    }

    fun generateKeyframeForComposer() {
        val state = _composer.value
        val prompt = state.prompt.trim()
        if (prompt.isEmpty()) {
            _keyframeState.value = KeyframeState.Error("Avval sahna promptini yozing.")
            return
        }
        viewModelScope.launch {
            _keyframeState.value = KeyframeState.Generating
            try {
                val bitmap = aiDirector.generateKeyframeImage(prompt, state.aspectRatio)
                _keyframeState.value = KeyframeState.Ready(bitmap)
                _composer.update {
                    it.copy(
                        mode = GenerationMode.IMAGE_TO_VIDEO,
                        attachedMedia = MediaAttachment(
                            displayName = "ai_keyframe.png",
                            isVideo = false,
                            frames = listOf(bitmap),
                            width = bitmap.width,
                            height = bitmap.height,
                        ),
                        mediaError = null,
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Keyframe generation timed out", e)
                _keyframeState.value = KeyframeState.Error("Rasm yaratish vaqti tugadi (60s).")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Keyframe generation failed", e)
                _keyframeState.value = KeyframeState.Error(
                    e.localizedMessage
                        ?: "AI kadr yaratishda xato (Blaze rejasi talab qilinishi mumkin).",
                )
            }
        }
    }

    fun generateKeyframeForProject(project: VideoProject) {
        viewModelScope.launch {
            _keyframeState.value = KeyframeState.Generating
            try {
                val ratio = AspectRatioOption.entries.firstOrNull {
                    it.wireValue == project.aspectRatio
                } ?: AspectRatioOption.LANDSCAPE
                val bitmap = aiDirector.generateKeyframeImage(project.enhancedPrompt, ratio)
                _projectKeyframes.update { it + (project.id to bitmap) }
                _keyframeState.value = KeyframeState.Ready(bitmap)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Project keyframe timed out", e)
                _keyframeState.value = KeyframeState.Error("Rasm yaratish vaqti tugadi (60s).")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Project keyframe failed", e)
                _keyframeState.value = KeyframeState.Error(
                    e.localizedMessage
                        ?: "AI kadr yaratishda xato (Firebase Blaze rejasi kerak bo'lishi mumkin).",
                )
            }
        }
    }

    fun clearKeyframeState() {
        _keyframeState.value = KeyframeState.Idle
    }

    fun clearGenerationState() {
        _generationState.value = GenerationState.Idle
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    fun generateProject(onCreated: (VideoProject) -> Unit) {
        val current = _composer.value
        val trimmedPrompt = current.prompt.trim()
        if (trimmedPrompt.isEmpty()) {
            _generationState.value = GenerationState.Error("Iltimos, sahna tavsifini kiriting.")
            return
        }
        if (current.mode == GenerationMode.IMAGE_TO_VIDEO && current.attachedMedia == null) {
            _generationState.value = GenerationState.Error("Rasmdan Video uchun boshlang'ich rasm tanlang.")
            return
        }
        if (current.mode == GenerationMode.VIDEO_TO_VIDEO && current.attachedMedia == null) {
            _generationState.value = GenerationState.Error("Videodan Video uchun manba video tanlang.")
            return
        }

        val profile = (profileState.value as? StreamState.Success)?.data
            ?: UserProfile(
                userId = currentUserId,
                displayName = userDisplayName,
                email = userEmail,
                credits = STARTING_CREDITS,
                costPerVideo = CREDIT_COST_PER_VIDEO,
                totalGenerated = 0L,
            )

        if (profile.credits < CREDIT_COST_PER_VIDEO) {
            _generationState.value = GenerationState.Error(
                "Kredit yetarli emas! Kamida $CREDIT_COST_PER_VIDEO kredit talab qilinadi.",
            )
            return
        }

        viewModelScope.launch {
            _generationState.value = GenerationState.Running("AI rejissyor ssenariy tuzmoqda...")
            try {
                // Ensure profile doc exists before atomic batch update
                repository.ensureUserProfile(userDisplayName, userEmail)

                val plan = aiDirector.generateDirectorPlan(
                    mode = current.mode,
                    userPrompt = trimmedPrompt,
                    aspectRatio = current.aspectRatio,
                    resolution = current.resolution,
                    durationSeconds = current.durationSeconds,
                    stylePreset = current.stylePreset,
                    cameraPreset = current.cameraPreset,
                    audioEnabled = current.audioEnabled,
                    media = current.attachedMedia,
                    onStreamProgress = { chars ->
                        _generationState.value = GenerationState.Running(
                            stepLabel = "Veo 3.1 prompti va kadrlar shakllanmoqda...",
                            streamedChars = chars,
                        )
                    },
                )

                _generationState.value = GenerationState.Running(
                    stepLabel = "Loyiha saqlanmoqda (−5 kredit)...",
                )

                val saveResult = repository.createProjectAndDeductCredits(
                    currentProfile = profile,
                    mode = current.mode,
                    userPrompt = trimmedPrompt,
                    plan = plan,
                    aspectRatio = current.aspectRatio,
                    resolution = current.resolution,
                    durationSeconds = current.durationSeconds,
                    stylePreset = current.stylePreset,
                    cameraPreset = current.cameraPreset,
                    audioEnabled = current.audioEnabled,
                    sourceMediaName = current.attachedMedia?.displayName,
                )

                saveResult.fold(
                    onSuccess = { project ->
                        // Keep attached frame preview associated with newly created project in memory
                        current.attachedMedia?.frames?.firstOrNull()?.let { frame ->
                            _projectKeyframes.update { it + (project.id to frame) }
                        }
                        _generationState.value = GenerationState.Success(project)
                        onCreated(project)
                    },
                    onFailure = { error ->
                        _generationState.value = GenerationState.Error(
                            error.localizedMessage ?: "Loyihani bulutga saqlashda xatolik.",
                        )
                    },
                )
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Director generation timed out", e)
                _generationState.value = GenerationState.Error(
                    "AI javob berishi kechikdi. Iltimos, qayta urinib ko'ring.",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Director generation failed", e)
                _generationState.value = GenerationState.Error(
                    e.localizedMessage ?: "Generatsiyada xatolik yuz berdi.",
                )
            }
        }
    }

    fun markRenderQueued(project: VideoProject) {
        viewModelScope.launch {
            val result = repository.updateProjectStatus(project.id, ProjectStatus.RENDER_PENDING)
            result.fold(
                onSuccess = { _toastMessage.value = "Render navbatiga qo'shildi." },
                onFailure = { _toastMessage.value = it.localizedMessage ?: "Holatni yangilashda xato." },
            )
        }
    }

    fun deleteProject(projectId: String, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            val result = repository.deleteProject(projectId)
            result.fold(
                onSuccess = {
                    _projectKeyframes.update { it - projectId }
                    _toastMessage.value = "Loyiha o'chirildi."
                    onDeleted()
                },
                onFailure = {
                    _toastMessage.value = it.localizedMessage ?: "Loyihani o'chirishda xato."
                },
            )
        }
    }

    companion object {
        fun provideFactory(
            currentUserId: String,
            displayName: String,
            email: String,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                StudioViewModel(
                    repository = StudioRepository(db),
                    aiDirector = AiDirectorService(),
                    currentUserId = currentUserId,
                    userDisplayName = displayName,
                    userEmail = email,
                )
            }
        }
    }
}
