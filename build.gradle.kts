plugins {
    id("com.android.library") version "8.7.3" apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

findProject(":dsh-host")?.layout?.buildDirectory?.set(layout.buildDirectory.dir("dsh-host"))
