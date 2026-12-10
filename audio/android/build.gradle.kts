import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "net.belllap.audio.android"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // The model is memory-mapped straight out of the APK, which needs it stored uncompressed.
    androidResources {
        noCompress += "tflite"
    }
}

/**
 * Stages stage 1 of the bell cascade as assets, exactly one of two sets:
 * - head build: `yamnet_emb.tflite` (two-output YAMNet) and `bell_head.json` from `audio/android/model/`, fetched from
 *   the private bucket by `scripts/bell/fetch-model.sh` (F50e). Each must match its sha in gradle.properties.
 * - fallback build (forks, no fetched files): the public `yamnet.tflite` (Apache-2.0), downloaded and sha-checked, so
 *   the 4 MB model never lands in git. The app then scores with the bell-family rule, as before F50.
 * Both sets carry `yamnet_labels.txt`, the label list packed inside the .tflite as a zip.
 */
/** Downloads the public base YAMNet into [into] unless it is already there, and checks its sha. */
abstract class YamnetTask : DefaultTask() {
    @get:Input abstract val url: Property<String>

    @get:Input abstract val sha256: Property<String>

    protected fun downloadBase(into: File): File {
        if (!into.isFile || digest(into) != sha256.get()) {
            into.parentFile.mkdirs()
            URI(url.get()).toURL().openStream().use { input -> into.outputStream().use { input.copyTo(it) } }
        }
        checkSha(into, sha256.get(), "belllap.yamnet.sha256")
        return into
    }

    protected fun checkSha(f: File, want: String, property: String) {
        val actual = digest(f)
        check(actual == want) { "${f.name} SHA-256 is $actual, not $property ($want)" }
    }

    private fun digest(f: File) =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
}

abstract class StageYamnet : YamnetTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val embModel: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val head: ConfigurableFileCollection

    @get:Input abstract val bellModelSha256: Property<String>

    @get:Input abstract val bellHeadSha256: Property<String>

    /** Keeps the downloaded base model across reruns, outside the staged assets. */
    @get:Internal abstract val cacheDir: DirectoryProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val dir = outputDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val model = embModel.singleFile
        val head = head.singleFile
        val present = listOf(model, head).filter { it.isFile }
        check(present.size != 1) {
            "only ${present.single().name} is in ${model.parent}; fetch both with scripts/bell/fetch-model.sh or remove it"
        }
        val staged = if (present.isEmpty()) {
            logger.warn("No bell head in ${model.parent}: this build has no bell head and falls back to base YAMNet.")
            File(dir, "yamnet.tflite").also { downloadBase(File(cacheDir.get().asFile, it.name)).copyTo(it) }
        } else {
            checkSha(model, bellModelSha256.get(), "belllap.bellModel.sha256")
            checkSha(head, bellHeadSha256.get(), "belllap.bellHead.sha256")
            head.copyTo(File(dir, head.name))
            File(dir, model.name).also { model.copyTo(it) }
        }
        ZipFile(staged).use { zip ->
            val entry = requireNotNull(zip.getEntry("yamnet_label_list.txt")) { "no label list inside ${staged.name}" }
            File(dir, "yamnet_labels.txt").writeBytes(zip.getInputStream(entry).readBytes())
        }
    }
}

/**
 * The base YAMNet as `yamnet_base.tflite`, in the instrumented test APK only, so `YamnetOnDeviceTest` can time trunk's
 * model against the head build's without the app APK carrying both.
 */
abstract class StageBaseYamnetForTest : YamnetTask() {
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        downloadBase(File(outputDir.get().asFile, "yamnet_base.tflite"))
    }
}

val stageYamnet = tasks.register<StageYamnet>("stageYamnet") {
    url.set(providers.gradleProperty("belllap.yamnet.url"))
    sha256.set(providers.gradleProperty("belllap.yamnet.sha256"))
    embModel.from(layout.projectDirectory.file("model/yamnet_emb.tflite"))
    head.from(layout.projectDirectory.file("model/bell_head.json"))
    bellModelSha256.set(providers.gradleProperty("belllap.bellModel.sha256"))
    bellHeadSha256.set(providers.gradleProperty("belllap.bellHead.sha256"))
    cacheDir.set(layout.buildDirectory.dir("yamnet-download"))
    outputDir.set(layout.buildDirectory.dir("generated/yamnet"))
}

val stageBaseYamnetForTest = tasks.register<StageBaseYamnetForTest>("stageBaseYamnetForTest") {
    url.set(providers.gradleProperty("belllap.yamnet.url"))
    sha256.set(providers.gradleProperty("belllap.yamnet.sha256"))
    outputDir.set(layout.buildDirectory.dir("generated/yamnetBaseForTest"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageYamnet, StageYamnet::outputDir)
        variant.androidTest?.sources?.assets
            ?.addGeneratedSourceDirectory(stageBaseYamnetForTest, StageBaseYamnetForTest::outputDir)
    }
}

dependencies {
    api(project(":audio:bell"))
    implementation(libs.litert)
    implementation(libs.timber)

    testImplementation(libs.junit)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(project(":testing:fixtures"))
    androidTestImplementation(libs.kotlinx.serialization.json)
}
