package com.example.service

import com.example.model.CaptureMode
import com.example.model.PipelineStatus
import com.example.model.ServiceRuntimeState
import com.example.model.SubtitleEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object ServiceStateBus {
    private val _state = MutableStateFlow(ServiceRuntimeState())
    val state: StateFlow<ServiceRuntimeState> = _state.asStateFlow()

    fun update(transform: (ServiceRuntimeState) -> ServiceRuntimeState) {
        _state.update(transform)
    }

    fun setRunning(running: Boolean, mode: CaptureMode?, status: PipelineStatus, detail: String) {
        _state.update {
            it.copy(
                isRunning = running,
                activeMode = mode,
                status = status,
                statusDetail = detail,
                errorMessage = if (status.isError) detail else null,
                silenceWarning = if (!running) null else it.silenceWarning,
                audioLevelRms = if (!running) 0f else it.audioLevelRms
            )
        }
    }

    fun pushSubtitle(
        englishText: String,
        persianText: String,
        isPartial: Boolean,
        engineLabel: String,
        latencyMs: Long
    ) {
        _state.update { current ->
            val newHistory = if (!isPartial && persianText.isNotBlank()) {
                val entry = SubtitleEntry(
                    id = System.currentTimeMillis(),
                    timestampMs = System.currentTimeMillis(),
                    englishText = englishText,
                    persianText = persianText,
                    isPartial = false,
                    engineLabel = engineLabel
                )
                (listOf(entry) + current.recentEntries).take(30)
            } else {
                current.recentEntries
            }

            current.copy(
                status = PipelineStatus.SHOWING_SUBTITLE,
                currentEnglish = englishText,
                currentPersian = persianText,
                recentEntries = newHistory,
                lastLatencyMs = if (latencyMs > 0L) latencyMs else current.lastLatencyMs,
                silenceWarning = null,
                errorMessage = null
            )
        }
    }

    fun clearHistory() {
        _state.update {
            it.copy(
                recentEntries = emptyList(),
                currentEnglish = "",
                currentPersian = ""
            )
        }
    }
}
