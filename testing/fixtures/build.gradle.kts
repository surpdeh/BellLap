plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":audio:source"))
    api(project(":vision:core"))
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

tasks.register<JavaExec>("generateFixtures") {
    group = "verification"
    description = "Writes the synthetic fixtures (WAV, PNG sequences, labels.json) to testing/fixtures/generated/."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("net.belllap.testing.fixtures.GenerateFixturesKt")
    args(layout.projectDirectory.dir("generated").asFile.absolutePath)
}

tasks.register<JavaExec>("bellBackgrounds") {
    group = "verification"
    description = "Writes AmbienceStream seeds and whistle, clap and horn clips for the bell training set (F50b) to build/bell-backgrounds/."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("net.belllap.testing.fixtures.BellBackgroundsKt")
    args(rootProject.layout.buildDirectory.dir("bell-backgrounds").get().asFile.absolutePath)
}
