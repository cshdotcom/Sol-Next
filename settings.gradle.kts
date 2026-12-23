pluginManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
    }
}

rootProject.name = "SolNext"
include(":sol-core", ":app")
// Optional private development dependency. Standard builds remain self-contained.
providers.gradleProperty("solDshHostDir").orNull?.let { path ->
    require(providers.gradleProperty("solLab").orNull == "true")
    require(file(path).resolve("build.gradle.kts").isFile())
    include(":dsh-host")
    project(":dsh-host").projectDir = file(path)
}
