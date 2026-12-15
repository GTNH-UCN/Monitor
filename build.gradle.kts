import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

// 一次构建只取一次北京时间，保证文件名、FML 注解和 mcmod.info 一致。
val releaseVersion = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
    .format(DateTimeFormatter.ofPattern("yyyy.MM.dd.HHmmss"))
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

val nodeBin = providers.gradleProperty("nodeBin").orNull
val npmName = if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm"
val npmExecutable = nodeBin?.let { File(it, npmName).absolutePath } ?: npmName
val webDir = layout.projectDirectory.dir("web")
val installWeb = tasks.register<Exec>("installWeb") {
    workingDir(webDir)
    commandLine(npmExecutable, "ci", "--no-audit", "--no-fund")
    if (nodeBin != null) environment("PATH", nodeBin + File.pathSeparator + System.getenv("PATH"))
    inputs.files(webDir.file("package.json"), webDir.file("package-lock.json"))
    outputs.dir(webDir.dir("node_modules"))
}
val buildWeb = tasks.register<Exec>("buildWeb") {
    dependsOn(installWeb)
    workingDir(webDir)
    commandLine(npmExecutable, "run", "build")
    if (nodeBin != null) environment("PATH", nodeBin + File.pathSeparator + System.getenv("PATH"))
    inputs.files(fileTree(webDir) {
        exclude("node_modules/**", "dist/**", "test-results/**", "playwright-report/**")
    })
    outputs.dir(webDir.dir("dist"))
}
tasks.processResources {
    inputs.property("releaseVersion", releaseVersion)
    dependsOn(buildWeb)
    from(webDir.dir("dist")) { into("dashboard") }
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
