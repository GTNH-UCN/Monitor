plugins {
    application
}

version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("dev.ruikoto.gtnhplatform:game-protocol:0.1.0")
    implementation("com.google.code.gson:gson:2.13.2")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.3")
}

application {
    mainClass = "dev.ruikoto.gtnhplatform.game.SimulatedAeReplayMain"
}

dependencyLocking {
    lockAllConfigurations()
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
    options.encoding = "UTF-8"
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.test {
    useJUnitPlatform()
}
