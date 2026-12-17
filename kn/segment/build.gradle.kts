plugins {
    id("indextranslator.native")
}

vendor {
    cinterop("sat", "sat")
    link("llama.cpp", "libllama.so")
    link("sat", "libsat.so")
}

kotlin {
    sourceSets {
        nativeMain.dependencies {
            api(project(":core"))
            api(project(":llama"))
        }
        nativeTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
