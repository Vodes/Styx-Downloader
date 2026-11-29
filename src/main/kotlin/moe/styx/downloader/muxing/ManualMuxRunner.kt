package moe.styx.downloader.muxing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import moe.styx.common.config.UnifiedConfig
import moe.styx.common.data.ProcessingOptions
import moe.styx.downloader.utils.getExecutableFromPath
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal val muxJson = Json {
    ignoreUnknownKeys = true
}

internal fun MutableList<String>.appendProcessingOptionFlags(
    options: ProcessingOptions,
    treatEnmAsEnglish: Boolean = true,
) {
    val flags = listOf(
        options.keepVideoOfPrevious to "--keep-video",
        options.keepAudioOfPrevious to "--keep-audio",
        options.fillAudioOfPrevious to "--fill-audio",
        options.keepBetterAudio to "--best-audio",
        options.keepSubsOfPrevious to "--keep-subs",
        options.keepSubsMissingLanguages to "--keep-subs-missing-languages",
        options.keepNonEnglish to "--keep-non-english",
        options.removeNewSubs to "--discard-new-subs",
        options.removeUnnecessary to "--remove-unnecessary",
        options.restyleSubs to "--restyle-subs",
        options.fixTagging to "--fix-tags",
        options.normalizeTrackNames to "--normalize-track-names",
        options.tppSubs to "--tpp",
    )
    flags.filter { it.first }.forEach { add(it.second) }
    for ((flag, languages) in listOf(
        "--audio-language" to options.audioLanguages,
        "--sub-language" to options.subLanguages,
        "--restyle-language" to options.restyleLanguages,
    )) {
        languages.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { addAll(listOf(flag, it)) }
    }
    if (options.manualAudioSync != 0L) add("--audio-sync=${options.manualAudioSync}")
    if (options.manualSubSync != 0L) add("--sub-sync=${options.manualSubSync}")
    if (!treatEnmAsEnglish) add("--no-treat-enm-as-english")
}

fun buildManualMuxCommand(
    python: File,
    request: ManualMuxRequest,
    dryRun: Boolean = false,
    progressJson: Boolean = false,
): List<String> {
    require(!(request.processing.keepAudioOfPrevious && request.processing.fillAudioOfPrevious)) {
        "Keep Audio and Fill Audio cannot be combined"
    }
    require(request.episodePadding >= 2) { "Episode padding must be at least 2" }
    if (request.inPlace) {
        require(request.donorPath == null) { "In-place metadata editing cannot be combined with a donor" }
    } else {
        val hasExplicitOutput = request.outDir != null || (request.mode == ManualMuxMode.SINGLE && request.outputFile != null)
        require(hasExplicitOutput) { "Output directory or output file is required unless editing in place" }
    }

    return buildList {
        addAll(listOf(python.absolutePath, "-m", "muxtools_styx", "--json"))
        when (request.mode) {
            ManualMuxMode.SINGLE -> {
                addAll(listOf("mux", request.targetPath.absolutePath))
                if (request.donorPath != null) addAll(listOf("--donor", request.donorPath.absolutePath))
                if (!request.episode.isNullOrBlank()) addAll(listOf("--episode", request.episode.trim()))
                if (request.inPlace) {
                    addAll(listOf("--output", request.targetPath.absolutePath))
                } else if (request.outputFile != null) {
                    addAll(listOf("--output", request.outputFile.absolutePath))
                } else {
                    addAll(listOf("--out-dir", request.outDir!!.absolutePath))
                    if (!request.outName.isNullOrBlank()) addAll(listOf("--out-name", request.outName.trim()))
                }
                if (request.overwrite && !request.inPlace) add("--overwrite")
            }

            ManualMuxMode.BATCH -> {
                addAll(listOf("batch", request.targetPath.absolutePath))
                if (request.donorPath != null) addAll(listOf("--donor-dir", request.donorPath.absolutePath))
                if (request.ignoreSeason) {
                    require(request.donorSeason == null && request.targetSeason == null) {
                        "Ignore season cannot be combined with donor or target season override"
                    }
                    add("--ignore-season")
                }
                if (request.donorSeason != null) {
                    require(request.donorPath != null) { "Donor season requires a donor directory" }
                    require(request.donorSeason >= 0) { "Donor season must be non-negative" }
                    addAll(listOf("--donor-season", request.donorSeason.toString()))
                }
                if (request.targetSeason != null) {
                    require(request.targetSeason >= 0) { "Target season must be non-negative" }
                    addAll(listOf("--target-season", request.targetSeason.toString()))
                }
                if (request.episodeOffset != 0) add("--episode-offset=${request.episodeOffset}")
                if (request.skipUnmatched) add("--skip-unmatched")
                if (request.inPlace) {
                    add("--in-place")
                } else {
                    addAll(listOf("--out-dir", request.outDir!!.absolutePath))
                    if (!request.outName.isNullOrBlank()) addAll(listOf("--out-name", request.outName.trim()))
                    if (request.overwrite) add("--overwrite")
                }
            }
        }

        if (dryRun) add("--dry-run")
        if (progressJson && !dryRun) add("--progress-json")
        if (request.episodePadding != 2) addAll(listOf("--episode-padding", request.episodePadding.toString()))
        if (!request.showName.isNullOrBlank()) addAll(listOf("--show-name", request.showName.trim()))
        if (!request.mkvTitle.isNullOrBlank()) addAll(listOf("--mkv-title", request.mkvTitle.trim()))
        if (!request.supplementalInfo.isNullOrBlank()) addAll(listOf("--supplemental-info", request.supplementalInfo.trim()))
        if (request.donorPath != null && !request.donorSupplementalInfo.isNullOrBlank()) {
            addAll(listOf("--donor-supplemental-info", request.donorSupplementalInfo.trim()))
        }
        appendProcessingOptionFlags(request.processing, request.treatEnmAsEnglish)
    }
}

internal fun parseProgressLine(line: String): MuxProgressEvent? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("{\"progress\":")) return null
    return runCatching { muxJson.decodeFromString<MuxProgressEnvelope>(trimmed).progress }.getOrNull()
}

internal fun parseErrorLine(line: String): MuxErrorDetailDto? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("{\"error\":")) return null
    return runCatching { muxJson.decodeFromString<MuxErrorEnvelope>(trimmed).error }.getOrNull()
}

private fun destroyProcessTree(process: Process) {
    runCatching {
        process.descendants().forEach { child -> runCatching { child.destroy() } }
        process.destroy()
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            process.descendants().forEach { child -> runCatching { child.destroyForcibly() } }
            process.destroyForcibly()
            process.waitFor(3, TimeUnit.SECONDS)
        }
    }
}

private fun defaultMuxWorkRoot(): File {
    val configured = runCatching { File(UnifiedConfig.configFile.parentFile, "Muxing") }.getOrNull()
    val root = configured ?: File(System.getProperty("java.io.tmpdir"), "styx-muxing")
    root.mkdirs()
    return root
}

private data class ProcessExecutionResult(
    val exitCode: Int,
    val stdoutLines: List<String>,
    val stderrLines: List<String>,
    val parsedError: MuxErrorDetailDto?,
)

private suspend fun runMuxProcess(
    command: List<String>,
    workDir: File? = null,
    onStderrLine: (String) -> Unit = {},
): ProcessExecutionResult = withContext(Dispatchers.IO) {
    val builder = ProcessBuilder(command)
    if (workDir != null) builder.directory(workDir)
    builder.environment()["PYTHONIOENCODING"] = "utf-8"
    builder.environment()["PYTHONUTF8"] = "1"
    val process = builder.start()

    val stdoutLines = CopyOnWriteArrayList<String>()
    val stderrLines = CopyOnWriteArrayList<String>()
    var parsedError: MuxErrorDetailDto? = null

    try {
        coroutineScope {
            val outJob = launch {
                runCatching {
                    process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                        lines.forEach { stdoutLines.add(it) }
                    }
                }
            }
            val errJob = launch {
                runCatching {
                    process.errorStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            val error = parseErrorLine(line)
                            if (error != null) {
                                parsedError = error
                            } else if (line.isNotBlank()) {
                                stderrLines.add(line)
                            }
                            runCatching { onStderrLine(line) }
                        }
                    }
                }
            }

            val exitCode = runInterruptible { process.waitFor() }
            outJob.join()
            errJob.join()
            ProcessExecutionResult(exitCode, stdoutLines.toList(), stderrLines.toList(), parsedError)
        }
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) {
            destroyProcessTree(process)
        }
        throw cancelled
    }
}

suspend fun dryRunManualMux(
    request: ManualMuxRequest,
    python: File? = getExecutableFromPath("python"),
): ManualMuxDryRunResult {
    val resolvedPython = python ?: return ManualMuxDryRunResult.Failure("Could not find python or python3 in PATH")
    val command = runCatching { buildManualMuxCommand(resolvedPython, request, dryRun = true, progressJson = false) }
        .getOrElse { return ManualMuxDryRunResult.ValidationFailure("ValidationError", it.message ?: "Invalid mux options") }

    val exec = try {
        runMuxProcess(command)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        return ManualMuxDryRunResult.Failure("Failed to start muxtools-styx: ${e.message}")
    }

    if (exec.exitCode != 0) {
        val error = exec.parsedError
        if (error != null) {
            return ManualMuxDryRunResult.ValidationFailure(error.code, error.message, error.preflight, exec.stderrLines)
        }
        val fallback = exec.stderrLines.lastOrNull() ?: "muxtools-styx dry-run exited with code ${exec.exitCode}"
        return ManualMuxDryRunResult.Failure(fallback, exec.stderrLines)
    }

    val payload = exec.stdoutLines.lastOrNull { it.isNotBlank() }
        ?: return ManualMuxDryRunResult.Failure("muxtools-styx dry-run returned no output", exec.stderrLines)

    return runCatching {
        when (request.mode) {
            ManualMuxMode.SINGLE -> ManualMuxDryRunResult.SingleSuccess(muxJson.decodeFromString<MuxPlanDto>(payload), exec.stderrLines)
            ManualMuxMode.BATCH -> ManualMuxDryRunResult.BatchSuccess(muxJson.decodeFromString<BatchPreflightDto>(payload), exec.stderrLines)
        }
    }.getOrElse {
        ManualMuxDryRunResult.Failure("Failed to parse muxtools-styx dry-run output: ${it.message}", exec.stderrLines)
    }
}

suspend fun runManualMux(
    request: ManualMuxRequest,
    python: File? = getExecutableFromPath("python"),
    workRoot: File? = null,
    onProgress: (MuxProgressEvent) -> Unit = {},
    onLog: (String) -> Unit = {},
): ManualMuxRunResult {
    val resolvedPython = python ?: return ManualMuxRunResult.Failure(message = "Could not find python or python3 in PATH")
    val command = runCatching { buildManualMuxCommand(resolvedPython, request, dryRun = false, progressJson = true) }
        .getOrElse { return ManualMuxRunResult.Failure(code = "ValidationError", message = it.message ?: "Invalid mux options") }

    val root = runCatching { (workRoot ?: defaultMuxWorkRoot()).apply { mkdirs() } }
        .getOrElse { return ManualMuxRunResult.Failure(message = "Could not create mux work directory: ${it.message}") }
    val runId = UUID.randomUUID().toString()
    val stageDir = runCatching { Files.createTempDirectory(root.toPath(), "manual-").toFile() }
        .getOrElse { return ManualMuxRunResult.Failure(message = "Could not create staging directory: ${it.message}") }
    val logFile = File(root, "Manual Mux Log - $runId.txt")

    val logs = CopyOnWriteArrayList<String>()
    val completedOutputs = CopyOnWriteArrayList<File>()
    fun appendLog(line: String) {
        logs.add(line)
        runCatching { logFile.appendText("$line\n") }
        runCatching { onLog(line) }
    }

    return try {
        appendLog("Command: ${command.joinToString(" ")}")
        val exec = runMuxProcess(
            command = command,
            workDir = stageDir,
            onStderrLine = { line ->
                val progress = parseProgressLine(line)
                if (progress != null) {
                    if (progress.event == "episode_done" && !progress.output.isNullOrBlank()) {
                        completedOutputs.add(File(progress.output))
                    }
                    runCatching { onProgress(progress) }
                    return@runMuxProcess
                }
                val error = parseErrorLine(line)
                if (error != null) {
                    appendLog("ERROR [${error.code}]: ${error.message}")
                    return@runMuxProcess
                }
                if (line.isNotBlank()) {
                    appendLog(line)
                }
            },
        )

        if (exec.exitCode != 0) {
            val error = exec.parsedError
            return if (error != null) {
                ManualMuxRunResult.Failure(error.code, error.message, error.preflight, logs.toList(), logFile)
            } else {
                val fallback = exec.stderrLines.lastOrNull() ?: "muxtools-styx exited with code ${exec.exitCode}"
                ManualMuxRunResult.Failure(message = fallback, logs = logs.toList(), logFile = logFile)
            }
        }

        val payload = exec.stdoutLines.lastOrNull { it.isNotBlank() }
            ?: return ManualMuxRunResult.Failure(message = "muxtools-styx returned no output", logs = logs.toList(), logFile = logFile)

        runCatching {
            when (request.mode) {
                ManualMuxMode.SINGLE -> {
                    val parsed = muxJson.decodeFromString<SingleMuxOutputDto>(payload)
                    ManualMuxRunResult.Success(listOf(File(parsed.output)), emptyList(), logs.toList(), logFile)
                }

                ManualMuxMode.BATCH -> {
                    val parsed = muxJson.decodeFromString<BatchMuxOutputDto>(payload)
                    ManualMuxRunResult.Success(
                        parsed.outputs.map { File(it) },
                        parsed.skipped.map { File(it) },
                        logs.toList(),
                        logFile,
                    )
                }
            }
        }.getOrElse {
            ManualMuxRunResult.Failure(
                message = "Failed to parse muxtools-styx output: ${it.message}",
                logs = logs.toList(),
                logFile = logFile,
            )
        }
    } catch (_: CancellationException) {
        appendLog("Cancellation requested; stopped muxtools-styx.")
        ManualMuxRunResult.Cancelled(completedOutputs.toList(), logs.toList(), logFile)
    } catch (e: Exception) {
        appendLog("ERROR: ${e.message ?: e::class.simpleName}")
        ManualMuxRunResult.Failure(message = e.message ?: "Mux execution failed", logs = logs.toList(), logFile = logFile)
    } finally {
        runCatching { stageDir.deleteRecursively() }
    }
}
