// The convention of every module: Kotlin/Native for the two Linux targets the engines are built for, kotlinx.serialization, and the
// `vendor` extension, which points cinterop and the linker at the libraries of ../vendor.

import indextranslator.gradle.Vendor
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
}

extensions.create<Vendor>("vendor", project)

extensions.configure<KotlinMultiplatformExtension> {
    linuxX64()
    linuxArm64()
    compilerOptions {
        optIn.addAll("kotlinx.cinterop.ExperimentalForeignApi", "kotlin.uuid.ExperimentalUuidApi")
        allWarningsAsErrors.set(false)
    }
}
