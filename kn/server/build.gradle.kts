import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("indextranslator.native")
}

vendor {
    // Every library is linked in (NEEDED), so all are loaded at startup; libsoxr in particular is then already loaded
    // when audio.cpp dlopens it by its bare name, whatever the order of the -l options
    linkAll()
}

/** docs/openapi.yaml as a constant, served by GET /api/v1/openapi.yaml; there is no file serving. */
val generateSpec = tasks.register("generateSpec") {
    val spec = rootProject.file("../docs/openapi.yaml")
    val out = layout.buildDirectory.dir("generated/spec")
    inputs.file(spec)
    outputs.dir(out)
    doLast {
        // As escaped string literals, in chunks that stay well below the size limit of one constant
        fun literal(text: String) = buildString {
            append('"')
            for (c in text) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '$' -> append("\\$")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
            append('"')
        }
        val chunks = spec.readText().chunked(8_000).joinToString(",\n") { "    " + literal(it) }
        val file = out.get().file("indextranslator/server/OpenApiSpec.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "// Generated from docs/openapi.yaml by the generateSpec task; do not edit.\n" +
                "package indextranslator.server\n\n" +
                "internal val OPENAPI_SPEC: String = listOf(\n$chunks,\n).joinToString(\"\")\n",
        )
    }
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable {
            baseName = "index-translator"
            entryPoint = "indextranslator.server.main"
        }
    }
    sourceSets {
        nativeMain {
            kotlin.srcDir(generateSpec)
            dependencies {
                implementation(project(":core"))
                implementation(project(":llama"))
                implementation(project(":segment"))
                implementation(project(":audio"))
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.content.negotiation)
                implementation(libs.ktor.server.status.pages)
                implementation(libs.ktor.serialization.kotlinx.json)
            }
        }
        nativeTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.server.test.host)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
