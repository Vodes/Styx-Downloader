import moe.styx.common.data.ProcessingOptions
import moe.styx.downloader.muxing.*
import java.io.File
import kotlin.test.*

class ManualMuxTests {
    private val python = File("python")

    private fun flagValue(args: List<String>, flag: String): String {
        val index = args.indexOf(flag)
        assertTrue(index >= 0 && index + 1 < args.size, "Expected $flag with value in $args")
        return args[index + 1]
    }

    @Test
    fun buildsSingleAndBatchCommandsAcrossModes() {
        val target = File("target/Show - 01.mkv")
        val donor = File("donor/Show - 01.mkv")
        val outDir = File("out")

        val singleTwoFile = buildManualMuxCommand(
            python,
            ManualMuxRequest(
                mode = ManualMuxMode.SINGLE,
                targetPath = target,
                donorPath = donor,
                outDir = outDir,
                outName = "Show - ${'$'}ep${'$'}.mkv",
                episode = "01",
                episodePadding = 3,
                overwrite = true,
                treatEnmAsEnglish = false,
                supplementalInfo = "Target [ADN]",
                donorSupplementalInfo = "Donor [CR]",
                processing = ProcessingOptions(fillAudioOfPrevious = true, manualAudioSync = -125, manualSubSync = 250),
            ),
            progressJson = true,
        )
        assertEquals(listOf("mux", target.absolutePath), singleTwoFile.subList(4, 6))
        assertEquals(donor.absolutePath, flagValue(singleTwoFile, "--donor"))
        assertEquals(outDir.absolutePath, flagValue(singleTwoFile, "--out-dir"))
        assertEquals("3", flagValue(singleTwoFile, "--episode-padding"))
        for (flag in listOf("--overwrite", "--progress-json", "--no-treat-enm-as-english", "--fill-audio", "--audio-sync=-125", "--sub-sync=250")) {
            assertTrue(flag in singleTwoFile, flag)
        }

        val singleInPlace = buildManualMuxCommand(
            python,
            ManualMuxRequest(mode = ManualMuxMode.SINGLE, targetPath = target, inPlace = true, overwrite = true),
            dryRun = true,
            progressJson = true,
        )
        assertEquals(target.absolutePath, flagValue(singleInPlace, "--output"))
        assertTrue("--dry-run" in singleInPlace)
        assertTrue("--progress-json" in singleInPlace)
        assertFalse("--overwrite" in singleInPlace)

        val dryRunNoProgress = buildManualMuxCommand(
            python,
            ManualMuxRequest(mode = ManualMuxMode.SINGLE, targetPath = target, inPlace = true),
            dryRun = true,
            progressJson = false,
        )
        assertFalse("--progress-json" in dryRunNoProgress)

        val batchTwoFolder = buildManualMuxCommand(
            python,
            ManualMuxRequest(
                mode = ManualMuxMode.BATCH,
                targetPath = File("targets"),
                donorPath = File("donors"),
                outDir = outDir,
                donorSeason = 2,
                episodeOffset = -1,
                skipUnmatched = true,
                processing = ProcessingOptions(keepAudioOfPrevious = true, autoSync = true),
                episodeSyncOverrides = mapOf("04" to EpisodeSyncOverride(-1128, -1128)),
            ),
        )
        assertEquals(listOf("batch", File("targets").absolutePath), batchTwoFolder.subList(4, 6))
        assertEquals(File("donors").absolutePath, flagValue(batchTwoFolder, "--donor-dir"))
        assertEquals("2", flagValue(batchTwoFolder, "--donor-season"))
        assertTrue("--episode-offset=-1" in batchTwoFolder)
        assertTrue("--episode-sync=04:-1128,-1128" in batchTwoFolder)
        assertTrue("--skip-unmatched" in batchTwoFolder)

        val batchInPlace = buildManualMuxCommand(
            python,
            ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = File("targets"), inPlace = true, targetSeason = 1),
        )
        assertTrue("--in-place" in batchInPlace)
        assertEquals("1", flagValue(batchInPlace, "--target-season"))
        assertFalse("--out-dir" in batchInPlace)

        val batchIgnoreSeason = buildManualMuxCommand(
            python,
            ManualMuxRequest(
                mode = ManualMuxMode.BATCH,
                targetPath = File("targets"),
                donorPath = File("donors"),
                outDir = outDir,
                ignoreSeason = true
            ),
        )
        assertTrue("--ignore-season" in batchIgnoreSeason)
    }

    @Test
    fun rejectsInvalidCommandCombinations() {
        val target = File("target")
        val donor = File("donor")
        val outDir = File("out")

        // Missing output when not in-place would otherwise write into temp stageDir.
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(python, ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = target))
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(python, ManualMuxRequest(mode = ManualMuxMode.SINGLE, targetPath = target))
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(
                python,
                ManualMuxRequest(
                    mode = ManualMuxMode.SINGLE,
                    targetPath = target,
                    outDir = outDir,
                    processing = ProcessingOptions(keepAudioOfPrevious = true, fillAudioOfPrevious = true),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(python, ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = target, donorPath = donor, inPlace = true))
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(python, ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = target, outDir = outDir, donorSeason = 1))
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(
                python,
                ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = target, donorPath = donor, outDir = outDir, donorSeason = -1)
            )
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(python, ManualMuxRequest(mode = ManualMuxMode.BATCH, targetPath = target, outDir = outDir, targetSeason = -1))
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(
                python,
                ManualMuxRequest(
                    mode = ManualMuxMode.BATCH,
                    targetPath = target,
                    donorPath = donor,
                    outDir = outDir,
                    targetSeason = 1,
                    ignoreSeason = true
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            buildManualMuxCommand(
                python,
                ManualMuxRequest(
                    mode = ManualMuxMode.SINGLE,
                    targetPath = target,
                    donorPath = donor,
                    outDir = outDir,
                    processing = ProcessingOptions(autoSync = true, manualAudioSync = 100),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            buildMuxPreviewCommand(
                python,
                MuxPreviewRequest(
                    targetPath = target,
                    donorPath = donor,
                    processing = ProcessingOptions(autoSync = true, manualAudioSync = 100),
                ),
                File("preview.mp4"),
            )
        }
    }

    @Test
    fun buildsAutoSyncAndMuxPreviewCommands() {
        val target = File("target/Show - 01.mkv")
        val donor = File("donor/Show - 01.mkv")
        val outDir = File("out")

        val autoSyncCmd = buildManualMuxCommand(
            python,
            ManualMuxRequest(
                mode = ManualMuxMode.SINGLE,
                targetPath = target,
                donorPath = donor,
                outDir = outDir,
                processing = ProcessingOptions(fillAudioOfPrevious = true, autoSync = true),
            ),
            dryRun = true,
        )
        assertTrue("--auto-sync" in autoSyncCmd)
        assertFalse(autoSyncCmd.any { it.startsWith("--audio-sync") })

        val previewOut = File("previews/clip.mp4")
        val donorPreviewCmd = buildMuxPreviewCommand(
            python,
            MuxPreviewRequest(
                targetPath = target,
                donorPath = donor,
                processing = ProcessingOptions(fillAudioOfPrevious = true, autoSync = true, restyleSubs = true),
                startSeconds = 120.0,
                durationSeconds = 15.0,
                audioIndex = 1,
                subIndex = 0,
                audioSyncOverride = -1001,
                subSyncOverride = -1001,
                burnSubs = true,
                height = 720,
            ),
            previewOut,
        )
        assertEquals(listOf("preview", target.absolutePath), donorPreviewCmd.subList(4, 6))
        assertEquals(donor.absolutePath, flagValue(donorPreviewCmd, "--donor"))
        assertEquals(previewOut.absolutePath, flagValue(donorPreviewCmd, "--output"))
        assertEquals("120.0", flagValue(donorPreviewCmd, "--start"))
        assertEquals("15.0", flagValue(donorPreviewCmd, "--duration"))
        assertEquals("1", flagValue(donorPreviewCmd, "--audio-index"))
        assertEquals("0", flagValue(donorPreviewCmd, "--sub-index"))
        assertTrue("--audio-sync-override=-1001" in donorPreviewCmd)
        assertTrue("--sub-sync-override=-1001" in donorPreviewCmd)
        assertTrue("--fill-audio" in donorPreviewCmd)
        assertTrue("--restyle-subs" in donorPreviewCmd)
        // Explicit preview overrides skip redundant auto-sync correlation.
        assertFalse("--auto-sync" in donorPreviewCmd)

        val singlePreviewCmd = buildMuxPreviewCommand(
            python,
            MuxPreviewRequest(
                targetPath = target,
                processing = ProcessingOptions(restyleSubs = true, removeUnnecessary = false, fixTagging = false),
                burnSubs = false,
            ),
            previewOut,
        )
        assertFalse("--donor" in singlePreviewCmd)
        assertTrue("--no-burn-subs" in singlePreviewCmd)
        assertTrue("--restyle-subs" in singlePreviewCmd)
    }

    @Test
    fun parsesPlanPreflightProgressAndValidationErrors() {
        val planJson = """
            {"mode":"remux","target":"/in/ep01.mkv","donor":"/donor/ep01.mkv","output":"/out/Show - 01.mkv",
             "will_overwrite":true,"mkv_title":"Show - 01","chapter_source":"/in/ep01.mkv","episode":"01","show_name":"Show",
             "tracks":[{"source":"donor","source_file":"/donor/ep01.mkv","kind":"subtitle","index":2,"mkvmerge_id":2,"relative_index":0,
               "codec":"ass","original_language":"en","final_language":"en","original_title":"Full","final_title":"English (CR)",
               "original_default":true,"final_default":true,"original_forced":false,"final_forced":false,
               "original_hearing_impaired":false,"final_hearing_impaired":false,"sync_ms":-50,"will_restyle":true}],
             "dropped_tracks":[],"attachments":[{"source":"donor","source_file":"/donor/ep01.mkv","keep_container_attachments":false,"container_attachment_count":5}],
             "sync":{"mode":"auto","status":"matched","synced_source":"donor","reference_audio_index":1,"reference_audio_language":"ja",
               "synced_audio_index":3,"synced_audio_language":"ja","measured_ms":-5064.0,"measured_frames":-121.415,"standard_score":17.59,
               "nearest_known_frames":-122,"nearest_known_label":"Crunchyroll Amazon intro","deviation_frames":0.585,"applied_frames":-122,
               "applied_audio_ms":-5088,"applied_sub_ms":-5088},
             "warnings":["warn"],"future_field":1}
        """.trimIndent()

        val plan = muxJson.decodeFromString<MuxPlanDto>(planJson)
        assertEquals("remux", plan.mode)
        assertEquals("/in/ep01.mkv", plan.chapterSource)
        assertEquals("subtitle", plan.tracks.single().kind)
        assertTrue(plan.tracks.single().willRestyle)
        assertEquals(5, plan.attachments.single().containerAttachmentCount)
        assertEquals("matched", plan.sync?.status)
        assertEquals(-122, plan.sync?.appliedFrames)
        assertEquals(-5088, plan.sync?.appliedAudioMs)

        val preflight = muxJson.decodeFromString<BatchPreflightDto>(
            """{"matches":[{"episode":{"number":1,"season":1,"label":"S01E01"},"target":"/in/ep01.mkv"}],"output_collisions":["/out/Show - 01.mkv"],"sync_failures":["/in/ep02.mkv"],"plans":[$planJson]}""",
        )
        assertEquals(1, preflight.plans.size)
        assertEquals(listOf("/out/Show - 01.mkv"), preflight.outputCollisions)
        assertEquals(listOf("/in/ep02.mkv"), preflight.syncFailures)

        val progress =
            parseProgressLine("""{"progress":{"event":"episode_done","index":1,"total":12,"episode":"01","output":"/out/Show - 01.mkv"}}""")
        assertEquals("episode_done", progress?.event)
        val preflightProgress =
            parseProgressLine("""{"progress":{"event":"preflight_episode_done","index":2,"total":12,"episode":"02","sync_status":"matched"}}""")
        assertEquals("preflight_episode_done", preflightProgress?.event)
        assertEquals(2, preflightProgress?.index)
        assertEquals(12, preflightProgress?.total)
        assertEquals("matched", preflightProgress?.syncStatus)
        assertNull(parseProgressLine("INFO muxtools | plain log"))

        val err =
            parseErrorLine("""{"error":{"code":"BatchValidationError","message":"unmatched","preflight":{"unmatched_targets":["/in/ep02.mkv"]}}}""")
        assertEquals("BatchValidationError", err?.code)
        assertEquals(listOf("/in/ep02.mkv"), err?.preflight?.unmatchedTargets)
        assertNull(parseErrorLine("plain stderr"))
    }
}
