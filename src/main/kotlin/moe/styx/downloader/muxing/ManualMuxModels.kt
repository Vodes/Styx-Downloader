package moe.styx.downloader.muxing

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import moe.styx.common.data.ProcessingOptions
import java.io.File

enum class ManualMuxMode {
    BATCH,
    SINGLE,
}

@Serializable
data class EpisodeSyncOverride(
    val audioMs: Int = 0,
    val subMs: Int = 0,
)

data class ManualMuxRequest(
    val mode: ManualMuxMode = ManualMuxMode.BATCH,
    val targetPath: File,
    val donorPath: File? = null,
    val outDir: File? = null,
    val outName: String? = null,
    val outputFile: File? = null,
    val mkvTitle: String? = null,
    val showName: String? = null,
    val episode: String? = null,
    val episodePadding: Int = 2,
    val inPlace: Boolean = false,
    val overwrite: Boolean = false,
    val donorSeason: Int? = null,
    val targetSeason: Int? = null,
    val ignoreSeason: Boolean = false,
    val episodeOffset: Int = 0,
    val skipUnmatched: Boolean = false,
    val supplementalInfo: String? = null,
    val donorSupplementalInfo: String? = null,
    val treatEnmAsEnglish: Boolean = true,
    val processing: ProcessingOptions = ProcessingOptions(removeUnnecessary = false, fixTagging = false),
    val episodeSyncOverrides: Map<String, EpisodeSyncOverride> = emptyMap(),
)

@Serializable
data class EpisodeKeyDto(
    val number: Int,
    val season: Int? = null,
    val raw: String? = null,
    val label: String = "",
)

@Serializable
data class BatchMatchDto(
    val episode: EpisodeKeyDto,
    val target: String,
    val donor: String? = null,
)

@Serializable
data class TrackPlanDto(
    val source: String,
    @SerialName("source_file")
    val sourceFile: String,
    val kind: String,
    val index: Int,
    @SerialName("mkvmerge_id")
    val mkvmergeId: Int,
    @SerialName("relative_index")
    val relativeIndex: Int,
    val codec: String,
    val channels: String? = null,
    @SerialName("original_language")
    val originalLanguage: String,
    @SerialName("final_language")
    val finalLanguage: String,
    @SerialName("original_title")
    val originalTitle: String? = null,
    @SerialName("final_title")
    val finalTitle: String? = null,
    @SerialName("original_default")
    val originalDefault: Boolean,
    @SerialName("final_default")
    val finalDefault: Boolean,
    @SerialName("original_forced")
    val originalForced: Boolean,
    @SerialName("final_forced")
    val finalForced: Boolean,
    @SerialName("original_hearing_impaired")
    val originalHearingImpaired: Boolean,
    @SerialName("final_hearing_impaired")
    val finalHearingImpaired: Boolean,
    @SerialName("sync_ms")
    val syncMs: Int = 0,
    @SerialName("will_restyle")
    val willRestyle: Boolean = false,
    @SerialName("restyle_skipped_reason")
    val restyleSkippedReason: String? = null,
)

@Serializable
data class AttachmentPlanDto(
    val source: String,
    @SerialName("source_file")
    val sourceFile: String,
    @SerialName("keep_container_attachments")
    val keepContainerAttachments: Boolean,
    @SerialName("container_attachment_count")
    val containerAttachmentCount: Int,
)

@Serializable
data class SyncPlanDto(
    val mode: String,
    val status: String,
    @SerialName("synced_source")
    val syncedSource: String,
    @SerialName("reference_audio_index")
    val referenceAudioIndex: Int? = null,
    @SerialName("reference_audio_language")
    val referenceAudioLanguage: String? = null,
    @SerialName("synced_audio_index")
    val syncedAudioIndex: Int? = null,
    @SerialName("synced_audio_language")
    val syncedAudioLanguage: String? = null,
    @SerialName("measured_ms")
    val measuredMs: Double? = null,
    @SerialName("measured_frames")
    val measuredFrames: Double? = null,
    @SerialName("standard_score")
    val standardScore: Double? = null,
    @SerialName("nearest_known_frames")
    val nearestKnownFrames: Int? = null,
    @SerialName("nearest_known_label")
    val nearestKnownLabel: String? = null,
    @SerialName("deviation_frames")
    val deviationFrames: Double? = null,
    @SerialName("applied_frames")
    val appliedFrames: Int? = null,
    @SerialName("applied_audio_ms")
    val appliedAudioMs: Int = 0,
    @SerialName("applied_sub_ms")
    val appliedSubMs: Int = 0,
    val reason: String? = null,
)

@Serializable
data class MuxPlanDto(
    val mode: String,
    val target: String,
    val donor: String? = null,
    val output: String,
    @SerialName("will_overwrite")
    val willOverwrite: Boolean = false,
    @SerialName("mkv_title")
    val mkvTitle: String? = null,
    @SerialName("chapter_source")
    val chapterSource: String,
    val episode: String? = null,
    @SerialName("show_name")
    val showName: String? = null,
    val tracks: List<TrackPlanDto> = emptyList(),
    @SerialName("dropped_tracks")
    val droppedTracks: List<TrackPlanDto> = emptyList(),
    val attachments: List<AttachmentPlanDto> = emptyList(),
    val sync: SyncPlanDto? = null,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class BatchPreflightDto(
    val matches: List<BatchMatchDto> = emptyList(),
    @SerialName("unmatched_targets")
    val unmatchedTargets: List<String> = emptyList(),
    @SerialName("unused_donors")
    val unusedDonors: List<String> = emptyList(),
    @SerialName("ambiguous_targets")
    val ambiguousTargets: Map<String, List<String>> = emptyMap(),
    @SerialName("ambiguous_donors")
    val ambiguousDonors: Map<String, List<String>> = emptyMap(),
    val skipped: List<String> = emptyList(),
    val outputs: List<String> = emptyList(),
    @SerialName("output_collisions")
    val outputCollisions: List<String> = emptyList(),
    @SerialName("parse_failures")
    val parseFailures: List<String> = emptyList(),
    @SerialName("sync_failures")
    val syncFailures: List<String> = emptyList(),
    val plans: List<MuxPlanDto> = emptyList(),
)

@Serializable
data class MuxProgressEvent(
    val event: String,
    val index: Int? = null,
    val total: Int? = null,
    val episode: String? = null,
    val target: String? = null,
    val donor: String? = null,
    val output: String? = null,
    val mode: String? = null,
    @SerialName("sync_status")
    val syncStatus: String? = null,
    val error: String? = null,
    val outputs: List<String> = emptyList(),
)

@Serializable
internal data class MuxProgressEnvelope(
    val progress: MuxProgressEvent,
)

@Serializable
internal data class MuxErrorDetailDto(
    val code: String,
    val message: String,
    val preflight: BatchPreflightDto? = null,
    val sync: SyncPlanDto? = null,
)

data class MuxPreviewRequest(
    val targetPath: File,
    val donorPath: File? = null,
    val processing: ProcessingOptions = ProcessingOptions(removeUnnecessary = false, fixTagging = false),
    val treatEnmAsEnglish: Boolean = true,
    val supplementalInfo: String? = null,
    val donorSupplementalInfo: String? = null,
    val startSeconds: Double? = null,
    val durationSeconds: Double = 20.0,
    val audioIndex: Int? = null,
    val subIndex: Int? = null,
    val burnSubs: Boolean = true,
    val audioSyncOverride: Int? = null,
    val subSyncOverride: Int? = null,
    val useMeasured: Boolean = false,
    val height: Int = 720,
)

@Serializable
data class MuxPreviewDto(
    val output: String,
    val target: String,
    val donor: String? = null,
    @SerialName("start_seconds")
    val startSeconds: Double,
    @SerialName("duration_seconds")
    val durationSeconds: Double,
    val video: TrackPlanDto,
    val audio: TrackPlanDto,
    @SerialName("audio_sync_ms")
    val audioSyncMs: Int = 0,
    val subtitle: TrackPlanDto? = null,
    @SerialName("sub_sync_ms")
    val subSyncMs: Int = 0,
    @SerialName("burned_subtitles")
    val burnedSubtitles: Boolean = false,
    @SerialName("restyled_subtitles")
    val restyledSubtitles: Boolean = false,
    val sync: SyncPlanDto? = null,
)

sealed interface MuxPreviewRunResult {
    data class Success(
        val preview: MuxPreviewDto,
        val outputFile: File,
        val logs: List<String> = emptyList(),
    ) : MuxPreviewRunResult

    data class Failure(
        val message: String,
        val code: String? = null,
        val sync: SyncPlanDto? = null,
        val logs: List<String> = emptyList(),
    ) : MuxPreviewRunResult
}

@Serializable
internal data class MuxErrorEnvelope(
    val error: MuxErrorDetailDto,
)

@Serializable
internal data class SingleMuxOutputDto(
    val output: String,
)

@Serializable
internal data class BatchMuxOutputDto(
    val outputs: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
)

sealed interface ManualMuxDryRunResult {
    data class SingleSuccess(
        val plan: MuxPlanDto,
        val logs: List<String> = emptyList(),
    ) : ManualMuxDryRunResult

    data class BatchSuccess(
        val preflight: BatchPreflightDto,
        val logs: List<String> = emptyList(),
    ) : ManualMuxDryRunResult

    data class ValidationFailure(
        val code: String,
        val message: String,
        val preflight: BatchPreflightDto? = null,
        val logs: List<String> = emptyList(),
        val sync: SyncPlanDto? = null,
    ) : ManualMuxDryRunResult

    data class Failure(
        val message: String,
        val logs: List<String> = emptyList(),
    ) : ManualMuxDryRunResult
}

sealed interface ManualMuxRunResult {
    data class Success(
        val outputs: List<File>,
        val skipped: List<File> = emptyList(),
        val logs: List<String> = emptyList(),
        val logFile: File? = null,
    ) : ManualMuxRunResult

    data class Cancelled(
        val completedOutputs: List<File>,
        val logs: List<String> = emptyList(),
        val logFile: File? = null,
    ) : ManualMuxRunResult

    data class Failure(
        val code: String? = null,
        val message: String,
        val preflight: BatchPreflightDto? = null,
        val logs: List<String> = emptyList(),
        val logFile: File? = null,
        val sync: SyncPlanDto? = null,
    ) : ManualMuxRunResult
}
