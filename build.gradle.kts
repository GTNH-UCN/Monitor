import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

val releaseVersion = providers.gradleProperty("modReleaseVersion").get()
version = releaseVersion
extra["modVersion"] = releaseVersion

repositories {
    mavenCentral()
}

dependencyLocking {
    lockAllConfigurations()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

tasks.named<ShadowJar>("shadowJar") {
    // SQLite 的 JNI 符号引用 org.sqlite 类名，保留软件包和原生资源路径。
    relocate("com.google.gson", "dev.ruikoto.gtnhmonitor.internal.gson")
    relocate("org.java_websocket", "dev.ruikoto.gtnhmonitor.internal.websocket")
    relocate("org.slf4j", "dev.ruikoto.gtnhmonitor.internal.slf4j")
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
}
