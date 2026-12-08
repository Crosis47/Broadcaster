plugins {
    id("com.modrinth.minotaur")
}

val modrinthToken = providers.environmentVariable("MODRINTH_TOKEN")
val buildNumber = providers.environmentVariable("BUILD_NUMBER")
val validateModrinthRelease by tasks.registering {
    doLast {
        check(!modrinthToken.orNull.isNullOrBlank()) { "MODRINTH_TOKEN is required for publication" }
        val number = buildNumber.orNull
        check(number?.matches(Regex("[1-9][0-9]*")) == true && number.toIntOrNull() != null) {
            "BUILD_NUMBER must be a positive 32-bit integer for publication"
        }
    }
}

tasks.modrinthSyncBody {
    dependsOn(validateModrinthRelease)
}
tasks.modrinth {
    dependsOn(tasks.modrinthSyncBody)
}

modrinth {
    token.set(modrinthToken.orElse(""))
    projectId.set("mcxboxbroadcast")
    versionName.set(buildNumber.map { "Build $it" })
    versionNumber.set(buildNumber)
    versionType.set("release")
    val releaseNotes = rootProject.file("release_notes.md")
    changelog.set(releaseNotes.exists().let {
        if (it) releaseNotes.readText() else ""
    })
    val catalog = the<VersionCatalogsExtension>().named("libs")
    gameVersions.add(catalog.findVersion("geyser-minecraft").get().requiredVersion)
    loaders.addAll("geyser")
    failSilently.set(false)

    syncBodyFrom.set(rootProject.file("README.md").readText())
}
