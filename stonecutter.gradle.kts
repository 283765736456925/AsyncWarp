plugins {
    id("dev.kikugie.stonecutter")
    id("net.neoforged.moddev") version "2.0.151" apply false
    id("net.neoforged.moddev.legacyforge") version "2.0.151" apply false
}

stonecutter active "1.21.1-neoforge" /* [SC] DO NOT EDIT */

stonecutter parameters {
    val loader = node.metadata.project.substringAfterLast('-')
    constants.match(loader, "neoforge", "forge", "fabric")
    constants["forgelike"] = loader == "neoforge" || loader == "forge"
}

tasks.register("runActiveClient") {
    group = "stonecutter"
    description = "Runs the Minecraft client for the currently active Stonecutter version."
    dependsOn("${stonecutter.current!!.project}:runClient")
}

tasks.register("buildAll") {
    group = "build"
    description = "Builds all configured Minecraft version/loader targets."
    dependsOn(stonecutter.versions.map { ":${it.project}:build" })
}
