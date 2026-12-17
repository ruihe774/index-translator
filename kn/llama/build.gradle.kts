plugins {
    id("indextranslator.native")
}

vendor {
    cinterop("llama", "llama.cpp")
    link("llama.cpp", "libllama.so")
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
