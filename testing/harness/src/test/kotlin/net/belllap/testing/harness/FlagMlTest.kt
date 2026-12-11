package net.belllap.testing.harness

import net.belllap.testing.fixtures.BoxLabel
import net.belllap.testing.fixtures.DistractorLabel
import net.belllap.testing.fixtures.FixtureWriter
import net.belllap.testing.fixtures.Fixtures
import net.belllap.testing.fixtures.Labels
import net.belllap.testing.fixtures.SceneRenderer
import net.belllap.testing.fixtures.SceneSpec
import net.belllap.vision.core.Frame
import net.belllap.vision.core.ImageSequenceFrameSource
import net.belllap.vision.flag.FlagBox
import net.belllap.vision.flag.MlFlagConfig
import net.belllap.vision.flag.ScoredBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FlagMlTest {
    private val sha = "ab".repeat(32)
    private val box = """{"x": 0.1, "y": 0.2, "width": 0.3, "height": 0.4, "score": 0.8}"""

    private fun dump(vararg frames: String, model: String = "\"lite0\"", sha256: String = "\"$sha\"") =
        """{"model": $model, "sha256": $sha256, "frames": [${frames.joinToString(", ")}]}"""

    private fun frames(n: Int) = List(n) { Frame(ImageSequenceFrameSource.ptsOf(it, 30.0), 100, 50, 100, PX) }

    @Test
    fun dumpMapsFractionsToPixelsAndFramesByPts() {
        val f = frames(2)
        val model = PrecomputedFlagBoxModel(FlagDump.parse(dump("[$box]", "[]")), f)
        assertEquals(listOf(ScoredBox(FlagBox(10, 10, 30, 20), 0.8f)), model.detect(f[0]))
        assertEquals(emptyList<ScoredBox>(), model.detect(f[1]))
        val stranger = Frame(f[1].ptsNs + 1, 100, 50, 100, PX)
        assertThrows(IllegalArgumentException::class.java) { model.detect(stranger) }
    }

    @Test
    fun malformedDumpsAreRejected() {
        val bad = listOf(
            "not json",
            "[]",
            dump("[$box]") + " trailing",
            """{"model": "m", "frames": [[$box]]}""",
            """{"model": "m", "sha256": "$sha", "frames": [], "extra": 1}""",
            dump("[$box]", model = "\"\""),
            dump("[$box]", model = "3"),
            dump("[$box]", sha256 = "\"abc\""),
            """{"model": "m", "sha256": "$sha", "frames": {}}""",
            dump(box),
            dump("[${box.replace(", \"score\": 0.8", "")}]"),
            dump("[${box.replace("}", ", \"label\": 1}")}]"),
            dump("[${box.replace("0.8", "\"0.8\"")}]"),
            dump("[${box.replace("0.8", "null")}]"),
            dump("[${box.replace("0.8", "NaN")}]"),
            dump("[${box.replace("0.8", "1.5")}]"),
            dump("[${box.replace(""""x": 0.1""", """"x": -0.1""")}]"),
            dump("[${box.replace(""""width": 0.3""", """"width": 0.95""")}]"),
            dump("[${box.replace(""""height": 0.4""", """"height": 0""")}]"),
        )
        bad.forEach { text ->
            assertThrows(text, IllegalArgumentException::class.java) { FlagDump.parse(text) }
        }
    }

    @Test
    fun aDumpOfAnotherLengthIsRejected() {
        val d = FlagDump.parse(dump("[$box]"))
        assertThrows(IllegalArgumentException::class.java) { PrecomputedFlagBoxModel(d, frames(2)) }
    }

    @Test
    fun overridesComeFromSystemProperties() {
        val dir = Files.createTempDirectory("dumps").toFile()
        val keys = mapOf(
            "ml" to dir.path,
            "ml.confirm" to "false",
            "ml.minScore" to "0.2",
            "ml.acceptScore" to "0.7",
            "ml.intervalMs" to "200",
        )
        try {
            assertNull(FlagMl.fromSystemProperties())
            keys.forEach { (k, v) -> System.setProperty("belllap.flag.$k", v) }
            val c = FlagMl.fromSystemProperties()!!.config
            assertEquals(
                MlFlagConfig(confirm = false, minScore = 0.2f, acceptScore = 0.7f, modelIntervalNs = 200_000_000L),
                c,
            )
        } finally {
            keys.keys.forEach { System.clearProperty("belllap.flag.$it") }
        }
    }

    /** Writes the synthetic flag and banner fixtures, with flag boxes labelled on some keyframes. */
    private fun fixtures(): Pair<File, Labels> {
        val root = Files.createTempDirectory("mlflag").toFile()
        FixtureWriter.write(root, listOf(Fixtures.flag(), Fixtures.banner()))
        val file = File(root, "flag/${Labels.FILE_NAME}")
        val labels = Labels.load(file)
        val keyframes = listOf(150, 200, 250, 480, 540).map {
            BoxLabel(it, FLAG.x / W, FLAG.y / H, FLAG.width / W, FLAG.height / H)
        }
        file.writeText(labels.copy(flagBoxes = keyframes).encode())
        return root to labels
    }

    /** A dump that boxes the flag (at [score]) on exactly the frames inside the labelled intervals. */
    private fun oracle(labels: Labels, count: Int, score: Double): String {
        val fps = requireNotNull(labels.fps)
        val b = """{"x": ${FLAG.x / W}, "y": ${FLAG.y / H}, "width": ${FLAG.width / W}, "height": ${FLAG.height / H}"""
        return dump(
            *Array(count) { i ->
                val t = ImageSequenceFrameSource.ptsOf(i, fps)
                if (labels.flagIntervals.any { t >= it.startNs && t < it.endNs }) "[$b, \"score\": $score}]" else "[]"
            },
        )
    }

    @Test
    fun replayScoresTheModelPathBesideF16AndLeavesF16Alone() {
        val (root, labels) = fixtures()
        val count = Fixtures.flag().frames!!.size
        val dumps = Files.createTempDirectory("dumps").toFile()
        File(dumps, "flag.json").writeText(oracle(labels, count, 0.9))
        val names = listOf("banner", "flag")
        val f16 = ReplayRunner.run(root, names)
        val both = ReplayRunner.run(root, names, flagMl = FlagMl(dumps))
        assertEquals(f16, both.filterKeys { "flag_ml" !in it })
        assertEquals(1.0, both.getValue("flag.flag_ml.box_recall"), 0.0)
        assertEquals(1.0, both.getValue("flag.flag_ml.box_precision"), 0.0)
        // Onset waits onNs and the end holds offNs (0.5 s each), so a perfect model scores about 0.8.
        assertTrue("iou", both.getValue("flag.flag_ml.iou") > 0.75)
        assertEquals(Math.ceil(count / 4.0), both.getValue("flag.flag_ml.model_runs"), 0.0)
        assertTrue("no dump, no model path", both.keys.none { it.startsWith("banner.flag_ml") })
        assertEquals(count, ReplayRunner.flagMlTrace.size)
        assertEquals(listOf("flag: lite0 $sha"), ReplayRunner.flagMlScored)
    }

    @Test
    fun anUnsureBoxCountsOnlyWhereTheTextureConfirmsIt() {
        val (root, labels) = fixtures()
        val count = Fixtures.flag().frames!!.size
        val dumps = Files.createTempDirectory("dumps").toFile()
        File(dumps, "flag.json").writeText(oracle(labels, count, 0.4))
        // On the banner fixture the model boxes the empty sky where the flag would be: never chequered.
        val sky = labels.copy(flagIntervals = listOf(labels.flagIntervals[0]))
        File(dumps, "banner.json").writeText(oracle(sky, count, 0.4))
        val names = listOf("banner", "flag")
        val confirmed = ReplayRunner.run(root, names, flagMl = FlagMl(dumps))
        assertEquals(1.0, confirmed.getValue("flag.flag_ml.texture_recall"), 0.0)
        assertEquals(1.0, confirmed.getValue("flag.flag_ml.box_recall"), 0.0)
        assertEquals(0.0, confirmed.getValue("banner.flag_ml.false_visible_ms"), 0.0)
        val alone = ReplayRunner.run(root, names, flagMl = FlagMl(dumps, MlFlagConfig(confirm = false)))
        assertTrue(alone.getValue("banner.flag_ml.false_visible_ms") > 0.0)
    }

    @Test
    fun aFurledFlagClipIsScoredAsAFlagNegativeAndAnUnmarkedOneIsNot() {
        val (root, _) = fixtures()
        val file = File(root, "banner/${Labels.FILE_NAME}")
        val banner = Labels.load(file)
        file.writeText(banner.copy(distractors = listOf(DistractorLabel(Labels.FURLED_FLAG_KIND, 0L))).encode())
        assertTrue(ReplayRunner.run(root, listOf("banner")).containsKey("banner.flag.false_visible_ms"))
        file.writeText(banner.copy(distractors = emptyList()).encode())
        assertTrue(ReplayRunner.run(root, listOf("banner")).keys.none { ".flag." in it })
    }

    private companion object {
        val PX = ByteArray(5000)
        val FLAG = FlagBox(SceneRenderer.FLAG_X, SceneRenderer.FLAG_Y, SceneRenderer.FLAG_W, SceneRenderer.FLAG_H)
        const val W = SceneSpec.WIDTH.toFloat()
        const val H = SceneSpec.HEIGHT.toFloat()
    }
}
