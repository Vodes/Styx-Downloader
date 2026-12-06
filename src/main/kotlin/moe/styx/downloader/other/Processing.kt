package moe.styx.downloader.other

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import moe.styx.common.data.ProcessingOptions
import moe.styx.common.json
import moe.styx.downloader.muxing.appendProcessingOptionFlags
import java.io.File

internal data class EffectiveProcessing(val options: ProcessingOptions, val skipped: List<String>)

internal fun prepareProcessing(options: ProcessingOptions?, hasDonor: Boolean, waitForPrevious: Boolean): EffectiveProcessing? {
    require(!waitForPrevious || hasDonor) { "Previous file is missing; waiting for it before import" }
    return options?.effectiveProcessing(hasDonor)
}

internal fun ProcessingOptions.effectiveProcessing(hasDonor: Boolean): EffectiveProcessing {
    require(!(keepAudioOfPrevious && fillAudioOfPrevious)) { "Keep Audio and Fill Audio cannot be combined" }
    require(!(autoSync && (manualAudioSync != 0L || manualSubSync != 0L))) { "Auto-sync cannot be combined with manual audio or subtitle sync" }
    if (hasDonor) return EffectiveProcessing(this, emptyList())
    val skipped = buildList {
        if (keepVideoOfPrevious) add("keep video")
        if (keepAudioOfPrevious) add("keep audio")
        if (fillAudioOfPrevious) add("fill audio")
        if (keepSubsOfPrevious) add("keep subtitles")
        if (keepSubsMissingLanguages) add("keep missing-language subtitles")
        if (keepNonEnglish) add("keep non-English subtitles")
        if (preferPreviousSubLanguages.isNotBlank()) add("prefer previous subtitles")
        if (removeNewSubs) add("discard new subtitles")
        if (manualAudioSync != 0L) add("audio delay")
        if (manualSubSync != 0L) add("subtitle delay")
        if (autoSync) add("auto-sync")
    }
    return EffectiveProcessing(
        copy(
            keepVideoOfPrevious = false, keepAudioOfPrevious = false, fillAudioOfPrevious = false,
            keepSubsOfPrevious = false, keepSubsMissingLanguages = false, keepNonEnglish = false,
            preferPreviousSubLanguages = "", removeNewSubs = false,
            manualAudioSync = 0, manualSubSync = 0, autoSync = false,
        ),
        skipped
    )
}

internal fun ProcessingOptions.usesDonor(): Boolean = keepVideoOfPrevious || keepAudioOfPrevious || fillAudioOfPrevious ||
    keepSubsOfPrevious || keepSubsMissingLanguages || keepNonEnglish || preferPreviousSubLanguages.isNotBlank() || removeNewSubs ||
    manualAudioSync != 0L || manualSubSync != 0L || autoSync || keepBetterAudio

internal fun hasMuxtoolsTokens(template: String): Boolean = Regex("\\$[^$]+\\$").containsMatchIn(template)

internal fun buildProcessingCommand(
    python: File,
    target: File,
    donor: File?,
    options: ProcessingOptions,
    stage: File,
    name: String,
    title: String,
    episode: String,
    show: String,
    supplementalInfo: String? = null,
    donorSupplementalInfo: String? = null,
): List<String> = buildList {
    addAll(
        listOf(
            python.absolutePath, "-m", "muxtools_styx", "--json", "mux", target.absolutePath,
            "--out-dir", stage.absolutePath, "--out-name", name, "--mkv-title", title,
            "--episode", episode, "--show-name", show
        )
    )
    if (donor != null && options.usesDonor()) addAll(listOf("--donor", donor.absolutePath))
    if (!supplementalInfo.isNullOrBlank()) addAll(listOf("--supplemental-info", supplementalInfo))
    if (donor != null && options.usesDonor() && !donorSupplementalInfo.isNullOrBlank())
        addAll(listOf("--donor-supplemental-info", donorSupplementalInfo))
    appendProcessingOptionFlags(options)
}

@Serializable
private data class MuxResult(val output: String)

internal fun readProcessingOutput(stdout: String, stage: File): File {
    // Some muxtools versions emit diagnostics on stdout before the final CLI result.
    val result = stdout.lineSequence().lastOrNull { it.isNotBlank() } ?: error("muxtools-styx returned no result")
    val output = File(json.decodeFromString<MuxResult>(result).output)
    require(output.isAbsolute && output.isFile) { "muxtools-styx did not return an existing absolute output file" }
    require(output.canonicalFile.parentFile == stage.canonicalFile && output.extension.equals("mkv", true)) {
        "muxtools-styx returned an output outside its staging directory or a non-MKV file"
    }
    return output
}

internal fun runProcessingCommand(commands: List<String>, stage: File, logFile: File): File {
    val stdoutFile = File(stage, "result.json")
    val exitCode = ProcessBuilder(commands).directory(stage)
        .redirectOutput(stdoutFile).redirectError(ProcessBuilder.Redirect.appendTo(logFile)).start().waitFor()
    val stdout = stdoutFile.readText()
    logFile.appendText(stdout)
    check(exitCode == 0) { "muxtools-styx exited with code $exitCode; see ${logFile.absolutePath}" }
    return readProcessingOutput(stdout, stage)
}
