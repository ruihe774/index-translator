plugins {
    // Only so that detekt finds the Kotlin plugin on the root project's class path; the modules get theirs from build-logic.
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
}

// Formatting and style: ktlint (Kotlin's coding conventions, as .editorconfig sets them) through Spotless.
//   ./gradlew spotlessCheck   fails on a difference
//   ./gradlew spotlessApply   rewrites the files
spotless {
    kotlin {
        target("**/*.kt")
        targetExclude("**/build/**")
        ktlint(libs.versions.ktlint.get())
    }
    kotlinGradle {
        target("**/*.kts")
        targetExclude("**/build/**")
        ktlint(libs.versions.ktlint.get())
    }
}

// Static analysis: detekt (complexity, bugs, exception handling; formatting stays with ktlint), one run over every module's
// sources, without type resolution. Rules are config/detekt.yml's on top of detekt's defaults.
//   ./gradlew detekt   (detektBaseline writes config/detekt-baseline.xml, which lists the findings to fix later)
detekt {
    buildUponDefaultConfig = true
    config.setFrom("config/detekt.yml")
    source.setFrom(
        subprojects.map { it.layout.projectDirectory.dir("src") } + layout.projectDirectory.dir("build-logic/src"),
    )
}
