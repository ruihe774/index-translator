plugins {
    id("indextranslator.native")
}

vendor {
    cinterop("audiocpp", "audio.cpp")
    cinterop("opus", "opus")
    cinterop("soxr", "soxr")
    link("soxr")
    link("audio.cpp")
    link("opus")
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
