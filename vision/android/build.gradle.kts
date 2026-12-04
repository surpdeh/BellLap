import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "net.belllap.vision.android"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // The model is memory-mapped straight out of the APK, which needs it stored uncompressed.
    androidResources {
        noCompress += "tflite"
    }
}

/**
 * Stages the F35 flag model as an asset. It is trained on consented footage, so it is never committed: it sits at
 * `vision/android/model/` when fetched from the private bucket (`scripts/flag/fetch-model.sh`). A present file must
 * match `belllap.flagModel.sha256` or the build fails; an absent one only warns, and the app falls back to the F16
 * texture detector, so forks and builds without the bucket stay green.
 */
abstract class StageFlagModel : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val model: ConfigurableFileCollection

    @get:Input abstract val sha256: Property<String>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val dir = outputDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val source = model.singleFile
        if (!source.isFile) {
            logger.warn("No flag model at $source: this build has no ML flag detector and falls back to F16.")
            return
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
        val actual = digest.joinToString("") { "%02x".format(it) }
        check(actual == sha256.get()) { "${source.name} SHA-256 $actual is not belllap.flagModel.sha256" }
        source.copyTo(File(dir, source.name))
    }
}

val stageFlagModel = tasks.register<StageFlagModel>("stageFlagModel") {
    model.from(layout.projectDirectory.file("model/flag_lite0_int8.tflite"))
    sha256.set(providers.gradleProperty("belllap.flagModel.sha256").orElse(""))
    outputDir.set(layout.buildDirectory.dir("generated/flagModel"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageFlagModel, StageFlagModel::outputDir)
    }
}

dependencies {
    api(project(":vision:flag"))
    implementation(libs.litert)
    implementation(libs.timber)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(project(":testing:fixtures"))
}
