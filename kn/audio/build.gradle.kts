plugins {
    id("indextranslator.native")
}

vendor {
    cinterop("audiocpp", "audio.cpp")
    cinterop("opus", "opus")
    cinterop("soxr", "soxr")
    link("soxr", "libsoxr.so.0")
    link("audio.cpp", "libaudiocpp.so")
    link("opus", "libopus.so.0")
}

kotlin {
    sourceSets {
        nativeMain.dependencies {
            api(project(":core"))
        }
        nativeTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
