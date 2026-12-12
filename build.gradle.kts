buildscript {
    dependencies {
        // Align javapoet to cached 1.13.0 (required by AGP 8.5.2 when Hilt plugin is absent)
        classpath("com.squareup:javapoet:1.13.0")
    }
}

plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    id("org.jetbrains.kotlin.kapt") version "1.9.24" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "1.9.24" apply false
}
