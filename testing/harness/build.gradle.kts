plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":testing:fixtures"))
    implementation(project(":audio:bell"))
    implementation(project(":vision:flag"))
    implementation(project(":vision:finishline"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

val reportsDir = layout.buildDirectory.dir("reports")
val flagMlKeys = listOf(
    "flag.ml",
    "flag.ml.confirm",
    "flag.ml.minScore",
    "flag.ml.acceptScore",
    "flag.ml.confirmMinShare",
    "flag.ml.intervalMs",
)

/** A relative `-Pflag.ml` dir is taken from the repo root, not from this module (the JavaExec working dir). */
fun flagMlValue(key: String, value: String): String =
    if (key == "flag.ml") rootProject.file(value).absolutePath else value

tasks.register<JavaExec>("replay") {
    group = "verification"
    description = "Replays fixtures through detectors, writes build/reports/metrics.json, checks thresholds.json."
    dependsOn(tasks.named("test"))
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("net.belllap.testing.harness.ReplayKt")
    val thresholds = rootProject.file("testing/thresholds.json")
    inputs.file(thresholds)
    outputs.dir(reportsDir)
    args(reportsDir.get().asFile.absolutePath, thresholds.absolutePath)
    // Stage 1 for the bell cascade: off by default; see scripts/bell/replay-yamnet.sh for the YAMNet passes.
    listOf("bell.dump", "bell.scores", "bell.head", "bell.ambienceHours").forEach { key ->
        providers.gradleProperty(key).orNull?.let {
            systemProperty("belllap.$key", it)
            inputs.property(key, it)
        }
    }
    providers.gradleProperty("bell.scores").orNull?.let { inputs.file(it) }
    providers.gradleProperty("bell.head").orNull?.let { inputs.file(it) }
    // F35 model path from precomputed detections: -Pflag.ml=<dir of <fixture>.json dumps> (see FlagMl.kt).
    flagMlKeys.forEach { key ->
        providers.gradleProperty(key).orNull?.let {
            systemProperty("belllap.$key", flagMlValue(key, it))
            inputs.property(key, it)
        }
    }
    providers.gradleProperty("flag.ml").orNull?.let { inputs.dir(rootProject.file(it)) }
}

tasks.register<JavaExec>("replayReal") {
    group = "verification"
    description = "Replays real footage fetched by scripts/fixtures/fetch.sh (report only). Skips cleanly if absent."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("net.belllap.testing.harness.ReplayReal")
    val root = rootProject.file("testing/fixtures/real")
    outputs.upToDateWhen { false } // fixtures live outside the build; always re-run
    outputs.dir(reportsDir)
    args(reportsDir.get().asFile.absolutePath, root.absolutePath)
    (listOf("bell.dump", "bell.scores", "bell.head", "flag.analysisWidth", "flag.cornerContrast") + flagMlKeys).forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty("belllap.$key", flagMlValue(key, it)) }
    }
}
