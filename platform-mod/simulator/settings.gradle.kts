rootProject.name = "gtnh-platform-game-simulator"

includeBuild("../protocol") {
    dependencySubstitution {
        substitute(module("dev.ruikoto.gtnhplatform:game-protocol")).using(project(":"))
    }
}
