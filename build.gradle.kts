buildscript { dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.20") } }
plugins {
    id("com.android.application") version "9.3.2" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
}
// Windows path limits: keep build output somewhere short when asked to.
providers.gradleProperty("outDir").orNull?.let { out ->
    allprojects { layout.buildDirectory.set(file("$out/${project.name}")) }
}
