plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

version = "0.1.0"
extra["modVersion"] = version

dependencyLocking {
    lockAllConfigurations()
}

sourceSets.main {
    java.srcDir("protocol/src/main/java")
    java.exclude("**/ReplayMain.java")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.test {
    dependsOn(gradle.includedBuild("protocol").task(":test"))
}
