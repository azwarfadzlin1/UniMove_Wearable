package com.example.unimove_wearable.tracking

import android.content.Context
import androidx.health.services.client.ExerciseClient
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.clearUpdateCallback
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseState
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseTypeCapabilities
import androidx.health.services.client.data.ExerciseUpdate
import androidx.health.services.client.endExercise
import androidx.health.services.client.getCapabilities
import androidx.health.services.client.pauseExercise
import androidx.health.services.client.resumeExercise
import androidx.health.services.client.startExercise
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.Instant
import kotlin.math.roundToInt

object FitnessTracker {
    private const val SYNC_INTERVAL_MS = 5_000L
    private const val PREFS_NAME = "unimove_prefs"
    private const val KEY_PENDING_SYNC = "pending_sync"
    private const val KEY_LAST_SEQUENCE_NUMBER = "last_sequenceNumber"

    private val _uiState = MutableStateFlow(TrackingUiState())
    val uiState: StateFlow<TrackingUiState> = _uiState.asStateFlow()

    private var exerciseClient: ExerciseClient? = null
    private var appContext: Context? = null
    private var lastSyncAttemptEpochMs: Long = 0L
    private var sessionId: Long = 0L
    private var nextSequenceNumber: Long = 0L
    private var lastAckedSequenceNumber: Long = 0L
    private val heartRates = mutableListOf<Int>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val callback = object : ExerciseUpdateCallback {
        override fun onAvailabilityChanged(
            dataType: DataType<*, *>,
            availability: Availability,
        ) {
            if (dataType == DataType.HEART_RATE_BPM) {
                _uiState.value = _uiState.value.copy(statusMessage = availability.toString())
            }
        }

        override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
            val state = update.exerciseStateInfo.state
            val checkpoint = update.activeDurationCheckpoint
            val latestMetrics = update.latestMetrics

            val hrList = latestMetrics.getData(DataType.HEART_RATE_BPM)
            val currentHeartRate = hrList.lastOrNull()?.value?.roundToInt() ?: _uiState.value.heartRate

            if (currentHeartRate != null && state == ExerciseState.ACTIVE) {
                heartRates.add(currentHeartRate)
            }

            val currentDistance =
                latestMetrics.getData(DataType.DISTANCE_TOTAL)?.total ?: _uiState.value.distanceMeters
            val currentSteps =
                latestMetrics.getData(DataType.STEPS_TOTAL)?.total ?: _uiState.value.steps

            val nextPhase = when {
                state.isEnded -> TrackingPhase.SUMMARY
                state == ExerciseState.ACTIVE -> TrackingPhase.RUNNING
                state == ExerciseState.USER_PAUSED || state == ExerciseState.AUTO_PAUSED -> TrackingPhase.PAUSED
                _uiState.value.phase == TrackingPhase.STOPPING -> TrackingPhase.STOPPING
                _uiState.value.phase == TrackingPhase.SUMMARY -> TrackingPhase.SUMMARY
                else -> TrackingPhase.STARTING
            }

            val elapsedMs = calculateElapsedMs(
                baseDurationMs = checkpoint?.activeDuration?.toMillis()
                    ?: _uiState.value.activeDurationBaseMs,
                checkpointEpochMs = checkpoint?.time?.toEpochMilli()
                    ?: _uiState.value.activeDurationCheckpointEpochMs,
                phase = nextPhase,
            )

            val summary = if (state.isEnded) {
                RunSummary(
                    sessionId = sessionId,
                    sequenceNumber = nextSequenceNumber + 1L,
                    durationMs = elapsedMs,
                    distanceMeters = currentDistance,
                    steps = currentSteps,
                    averageHeartRate = if (heartRates.isNotEmpty()) heartRates.average().roundToInt() else null,
                    paceMsPerKm = calculatePaceMsPerKm(elapsedMs, currentDistance),
                    timestamp = System.currentTimeMillis(),
                )
            } else {
                null
            }

            _uiState.value = _uiState.value.copy(
                phase = nextPhase,
                distanceMeters = currentDistance,
                steps = currentSteps,
                heartRate = currentHeartRate,
                activeDurationBaseMs = checkpoint?.activeDuration?.toMillis()
                    ?: _uiState.value.activeDurationBaseMs,
                activeDurationCheckpointEpochMs = checkpoint?.time?.toEpochMilli()
                    ?: _uiState.value.activeDurationCheckpointEpochMs,
                lastCompletedSessionId = if (state.isEnded) sessionId else _uiState.value.lastCompletedSessionId,
                statusMessage = null,
                errorMessage = null,
                summary = summary ?: _uiState.value.summary,
            )

            // Persist the final payload before publishing it. A fast phone ACK
            // can otherwise clear the flag before it is set, leaving a run
            // incorrectly marked as pending after a successful sync.
            if (state.isEnded) {
                summary?.let { savePendingSummary(it) }
            }

            maybeSendUpdate(
                distanceMeters = currentDistance,
                steps = currentSteps,
                heartRate = currentHeartRate,
                activeDurationMs = elapsedMs,
                ended = state.isEnded,
                summary = summary,
            )

            if (state.isEnded) {
                clearCallback()
            }
        }

        override fun onRegistered() = Unit

        override fun onRegistrationFailed(throwable: Throwable) {
            _uiState.value = _uiState.value.copy(
                phase = TrackingPhase.ERROR,
                errorMessage = throwable.message ?: "Unable to register Health Services callback.",
            )
        }

        override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) = Unit
    }

    fun initialize(context: Context) {
        if (appContext != null) {
            return
        }

        appContext = context.applicationContext
        exerciseClient = HealthServices.getClient(context.applicationContext).exerciseClient
        checkCapabilities()
        loadLastSummary()
        startConnectionMonitoring()
    }

    private fun startConnectionMonitoring() {
        val context = appContext ?: return
        val nodeClient = Wearable.getNodeClient(context)

        scope.launch {
            while (true) {
                try {
                    val isConnected = nodeClient.connectedNodes.await().isNotEmpty()
                    val wasConnected = _uiState.value.isPhoneConnected
                    if (wasConnected != isConnected) {
                        _uiState.value = _uiState.value.copy(isPhoneConnected = isConnected)
                        if (!wasConnected && isConnected) {
                            retryPendingSummarySync()
                        }
                    }
                } catch (_: Exception) {
                    // Ignore transient connection failures.
                }
                delay(5_000)
            }
        }
    }

    fun startTracking() {
        val client = exerciseClient ?: return

        if (_uiState.value.phase == TrackingPhase.RUNNING ||
            _uiState.value.phase == TrackingPhase.STARTING ||
            _uiState.value.phase == TrackingPhase.PAUSED
        ) {
            return
        }

        sessionId = System.currentTimeMillis()
        lastSyncAttemptEpochMs = 0L
        nextSequenceNumber = 0L
        lastAckedSequenceNumber = 0L
        heartRates.clear()
        clearPendingSummaryFlag()
        _uiState.value = TrackingUiState(
            phase = TrackingPhase.STARTING,
            isSupported = _uiState.value.isSupported,
            isPhoneConnected = _uiState.value.isPhoneConnected,
            statusMessage = "Preparing sensors",
        )

        client.setUpdateCallback(callback)

        scope.launch {
            runCatching {
                client.startExercise(
                    ExerciseConfig(
                        exerciseType = ExerciseType.RUNNING,
                        dataTypes = setOf(
                            DataType.HEART_RATE_BPM,
                            DataType.DISTANCE_TOTAL,
                            DataType.STEPS_TOTAL,
                        ),
                        isAutoPauseAndResumeEnabled = false,
                        isGpsEnabled = false,
                    ),
                )
            }.onFailure {
                clearCallback()
                _uiState.value = _uiState.value.copy(
                    phase = TrackingPhase.ERROR,
                    statusMessage = null,
                    errorMessage = it.message ?: "Unable to start workout.",
                )
            }
        }
    }

    fun stopTracking() {
        val client = exerciseClient ?: return

        if (_uiState.value.phase != TrackingPhase.RUNNING &&
            _uiState.value.phase != TrackingPhase.STARTING &&
            _uiState.value.phase != TrackingPhase.PAUSED
        ) {
            return
        }

        _uiState.value = _uiState.value.copy(
            phase = TrackingPhase.STOPPING,
            statusMessage = "Ending workout",
        )

        scope.launch {
            runCatching { client.endExercise() }
                .onFailure {
                    clearCallback()
                    _uiState.value = _uiState.value.copy(
                        phase = TrackingPhase.ERROR,
                        statusMessage = null,
                        errorMessage = it.message ?: "Unable to stop workout.",
                    )
                }
        }
    }

    fun pauseTracking() {
        val client = exerciseClient ?: return
        if (_uiState.value.phase != TrackingPhase.RUNNING) return

        scope.launch {
            runCatching { client.pauseExercise() }
        }
    }

    fun resumeTracking() {
        val client = exerciseClient ?: return
        if (_uiState.value.phase != TrackingPhase.PAUSED) return

        scope.launch {
            runCatching { client.resumeExercise() }
        }
    }

    fun handlePhoneAck(
        sessionId: Long,
        sequenceNumber: Long,
        accepted: Boolean,
    ) {
        if (sessionId != this.sessionId && _uiState.value.summary?.sessionId != sessionId) {
            return
        }

        lastAckedSequenceNumber = maxOf(lastAckedSequenceNumber, sequenceNumber)
        val pendingSummary = loadPendingSummary()
        if (pendingSummary != null &&
            pendingSummary.sessionId == sessionId &&
            pendingSummary.sequenceNumber == sequenceNumber
        ) {
            clearPendingSummaryFlag()
        }

        _uiState.value = _uiState.value.copy(
            lastSyncEpochMs = System.currentTimeMillis(),
            hasPendingSync = pendingSummary?.let {
                !(it.sessionId == sessionId && it.sequenceNumber == sequenceNumber)
            } ?: false,
            statusMessage = if (accepted) "Synced to phone" else "Phone already has this update",
        )
    }

    fun handlePhoneCommand(command: String, sessionId: Long?) {
        when (command) {
            "START" -> startTracking()
            "PAUSE" -> pauseTracking()
            "RESUME" -> resumeTracking()
            "STOP" -> {
                if (sessionId == null || sessionId == this.sessionId) {
                    stopTracking()
                }
            }
            "SYNC_STATUS" -> retryPendingSummarySync()
        }
    }

    fun finishSession() {
        _uiState.value = TrackingUiState(
            isSupported = _uiState.value.isSupported,
            isPhoneConnected = _uiState.value.isPhoneConnected,
            summary = _uiState.value.summary,
            hasPendingSync = _uiState.value.hasPendingSync,
            lastSyncEpochMs = _uiState.value.lastSyncEpochMs,
        )
    }

    fun reset() {
        clearCallback()
        _uiState.value = TrackingUiState(
            isSupported = _uiState.value.isSupported,
            isPhoneConnected = _uiState.value.isPhoneConnected,
            summary = _uiState.value.summary,
            hasPendingSync = _uiState.value.hasPendingSync,
            lastSyncEpochMs = _uiState.value.lastSyncEpochMs,
        )
    }

    private fun saveSummaryLocally(summary: RunSummary) {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putLong("last_sessionId", summary.sessionId)
            putLong(KEY_LAST_SEQUENCE_NUMBER, summary.sequenceNumber)
            putLong("last_durationMs", summary.durationMs)
            putFloat("last_distanceMeters", summary.distanceMeters.toFloat())
            putLong("last_steps", summary.steps)
            putInt("last_avgHeartRate", summary.averageHeartRate ?: 0)
            putLong("last_paceMsPerKm", summary.paceMsPerKm)
            putLong("last_timestamp", summary.timestamp)
            apply()
        }
    }

    private fun savePendingSummary(summary: RunSummary) {
        val context = appContext ?: return
        saveSummaryLocally(summary)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_SYNC, true)
            .apply()
        _uiState.value = _uiState.value.copy(hasPendingSync = true)
    }

    private fun clearPendingSummaryFlag() {
        val context = appContext ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_SYNC, false)
            .apply()
        _uiState.value = _uiState.value.copy(hasPendingSync = false)
    }

    private fun loadPendingSummary(): RunSummary? {
        val context = appContext ?: return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PENDING_SYNC, false) || !prefs.contains("last_sessionId")) {
            return null
        }

        return RunSummary(
            sessionId = prefs.getLong("last_sessionId", 0),
            sequenceNumber = prefs.getLong(KEY_LAST_SEQUENCE_NUMBER, 0),
            durationMs = prefs.getLong("last_durationMs", 0),
            distanceMeters = prefs.getFloat("last_distanceMeters", 0f).toDouble(),
            steps = prefs.getLong("last_steps", 0),
            averageHeartRate = prefs.getInt("last_avgHeartRate", 0).takeIf { it > 0 },
            paceMsPerKm = prefs.getLong("last_paceMsPerKm", 0),
            timestamp = prefs.getLong("last_timestamp", 0),
        )
    }

    private fun loadLastSummary() {
        val context = appContext ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains("last_sessionId")) {
            val lastSummarySequence = prefs.getLong(KEY_LAST_SEQUENCE_NUMBER, 0)
            nextSequenceNumber = maxOf(nextSequenceNumber, lastSummarySequence)
            _uiState.value = _uiState.value.copy(
                summary = RunSummary(
                    sessionId = prefs.getLong("last_sessionId", 0),
                    sequenceNumber = lastSummarySequence,
                    durationMs = prefs.getLong("last_durationMs", 0),
                    distanceMeters = prefs.getFloat("last_distanceMeters", 0f).toDouble(),
                    steps = prefs.getLong("last_steps", 0),
                    averageHeartRate = prefs.getInt("last_avgHeartRate", 0).takeIf { it > 0 },
                    paceMsPerKm = prefs.getLong("last_paceMsPerKm", 0),
                    timestamp = prefs.getLong("last_timestamp", 0),
                ),
            )
        }
        if (prefs.getBoolean(KEY_PENDING_SYNC, false)) {
            _uiState.value = _uiState.value.copy(hasPendingSync = true)
        }
    }

    private fun retryPendingSummarySync() {
        val summary = loadPendingSummary() ?: return
        val context = appContext ?: return
        val dataClient = Wearable.getDataClient(context)
        val request = PutDataMapRequest.create(
            "${DataLayerContracts.SESSION_SUMMARY_ROOT}/${summary.sessionId}",
        ).apply {
            dataMap.putLong(DataLayerContracts.KEY_SESSION_ID, summary.sessionId)
            dataMap.putLong(DataLayerContracts.KEY_TIMESTAMP, summary.timestamp)
            dataMap.putLong(DataLayerContracts.KEY_SEQUENCE_NUMBER, summary.sequenceNumber)
            dataMap.putLong(DataLayerContracts.KEY_ELAPSED_MS, summary.durationMs)
            dataMap.putDouble(DataLayerContracts.KEY_DISTANCE_METERS, summary.distanceMeters)
            dataMap.putLong(DataLayerContracts.KEY_STEPS, summary.steps)
            dataMap.putInt(DataLayerContracts.KEY_HEART_RATE, summary.averageHeartRate ?: 0)
            dataMap.putLong(DataLayerContracts.KEY_PACE_MS_PER_KM, summary.paceMsPerKm)
            dataMap.putBoolean(DataLayerContracts.KEY_IS_ENDED, true)
        }.asPutDataRequest().setUrgent()

        dataClient.putDataItem(request)
            .addOnSuccessListener {
                _uiState.value = _uiState.value.copy(lastSyncEpochMs = System.currentTimeMillis())
            }
            .addOnFailureListener {
                _uiState.value = _uiState.value.copy(hasPendingSync = true)
            }
    }

    private fun checkCapabilities() {
        val client = exerciseClient ?: return
        scope.launch {
            runCatching { client.getCapabilities() }
                .onSuccess { capabilities ->
                    val runningCapabilities =
                        capabilities.getExerciseTypeCapabilities(ExerciseType.RUNNING)
                    _uiState.value = _uiState.value.copy(
                        isSupported = supportsRequiredMetrics(runningCapabilities),
                    )
                }
                .onFailure {
                    _uiState.value = _uiState.value.copy(
                        isSupported = false,
                        errorMessage = it.message ?: "Unable to read Health Services capabilities.",
                    )
                }
        }
    }

    private fun supportsRequiredMetrics(capabilities: ExerciseTypeCapabilities): Boolean {
        val requiredMetrics = setOf(
            DataType.HEART_RATE_BPM,
            DataType.DISTANCE_TOTAL,
            DataType.STEPS_TOTAL,
        )
        return requiredMetrics.all { it in capabilities.supportedDataTypes }
    }

    private fun maybeSendUpdate(
        distanceMeters: Double,
        steps: Long,
        heartRate: Int?,
        activeDurationMs: Long,
        ended: Boolean,
        summary: RunSummary?,
    ) {
        val context = appContext ?: return
        val now = System.currentTimeMillis()

        if (!ended && now - lastSyncAttemptEpochMs < SYNC_INTERVAL_MS) {
            _uiState.value = _uiState.value.copy(hasPendingSync = true)
            return
        }

        lastSyncAttemptEpochMs = now
        _uiState.value = _uiState.value.copy(hasPendingSync = false)

        val paceMsPerKm = calculatePaceMsPerKm(activeDurationMs, distanceMeters)
        val dataClient = Wearable.getDataClient(context)

        if (!ended) {
            val liveSequenceNumber = nextSequenceNumber + 1L
            nextSequenceNumber = liveSequenceNumber

            val liveRequest = PutDataMapRequest.create(DataLayerContracts.LIVE_RUN_PATH).apply {
                dataMap.putLong(DataLayerContracts.KEY_SESSION_ID, sessionId)
                dataMap.putLong(DataLayerContracts.KEY_TIMESTAMP, now)
                dataMap.putLong(DataLayerContracts.KEY_SEQUENCE_NUMBER, liveSequenceNumber)
                dataMap.putLong(DataLayerContracts.KEY_ELAPSED_MS, activeDurationMs)
                dataMap.putDouble(DataLayerContracts.KEY_DISTANCE_METERS, distanceMeters)
                dataMap.putLong(DataLayerContracts.KEY_STEPS, steps)
                dataMap.putInt(DataLayerContracts.KEY_HEART_RATE, heartRate ?: 0)
                dataMap.putLong(DataLayerContracts.KEY_PACE_MS_PER_KM, paceMsPerKm)
                dataMap.putBoolean(DataLayerContracts.KEY_IS_ENDED, false)
            }.asPutDataRequest().setUrgent()

            dataClient.putDataItem(liveRequest)
                .addOnSuccessListener {
                    _uiState.value = _uiState.value.copy(lastSyncEpochMs = now, hasPendingSync = false)
                }
                .addOnFailureListener {
                    _uiState.value = _uiState.value.copy(hasPendingSync = true)
                }
            return
        }

        val finalSummary = summary ?: RunSummary(
            sessionId = sessionId,
            sequenceNumber = nextSequenceNumber + 1L,
            durationMs = activeDurationMs,
            distanceMeters = distanceMeters,
            steps = steps,
            averageHeartRate = heartRate,
            paceMsPerKm = paceMsPerKm,
            timestamp = now,
        )
        nextSequenceNumber = maxOf(nextSequenceNumber, finalSummary.sequenceNumber)

        val summaryRequest = PutDataMapRequest.create(
            "${DataLayerContracts.SESSION_SUMMARY_ROOT}/$sessionId",
        ).apply {
            dataMap.putLong(DataLayerContracts.KEY_SESSION_ID, finalSummary.sessionId)
            dataMap.putLong(DataLayerContracts.KEY_TIMESTAMP, finalSummary.timestamp)
            dataMap.putLong(DataLayerContracts.KEY_SEQUENCE_NUMBER, finalSummary.sequenceNumber)
            dataMap.putLong(DataLayerContracts.KEY_ELAPSED_MS, finalSummary.durationMs)
            dataMap.putDouble(DataLayerContracts.KEY_DISTANCE_METERS, finalSummary.distanceMeters)
            dataMap.putLong(DataLayerContracts.KEY_STEPS, finalSummary.steps)
            dataMap.putInt(DataLayerContracts.KEY_HEART_RATE, finalSummary.averageHeartRate ?: 0)
            dataMap.putLong(DataLayerContracts.KEY_PACE_MS_PER_KM, finalSummary.paceMsPerKm)
            dataMap.putBoolean(DataLayerContracts.KEY_IS_ENDED, true)
        }.asPutDataRequest().setUrgent()

        dataClient.putDataItem(summaryRequest)
            .addOnSuccessListener {
                _uiState.value = _uiState.value.copy(lastSyncEpochMs = now, hasPendingSync = true)
            }
            .addOnFailureListener {
                savePendingSummary(finalSummary)
            }
    }

    private fun clearCallback() {
        val client = exerciseClient ?: return
        scope.launch {
            runCatching { client.clearUpdateCallback(callback) }
        }
    }

    private fun calculateElapsedMs(
        baseDurationMs: Long,
        checkpointEpochMs: Long?,
        phase: TrackingPhase,
    ): Long {
        if (checkpointEpochMs == null) {
            return baseDurationMs
        }

        return if (phase == TrackingPhase.RUNNING) {
            baseDurationMs + (Instant.now().toEpochMilli() - checkpointEpochMs).coerceAtLeast(0L)
        } else {
            baseDurationMs
        }
    }

    private fun calculatePaceMsPerKm(
        elapsedMs: Long,
        distanceMeters: Double,
    ): Long {
        if (elapsedMs <= 0L || distanceMeters < 10.0) {
            return 0L
        }

        return (elapsedMs / (distanceMeters / 1_000.0)).toLong()
    }
}
