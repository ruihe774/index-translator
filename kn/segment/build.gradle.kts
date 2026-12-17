plugins {
    id("indextranslator.native")
}

vendor {
    cinterop("sat", "sat")
    link("llama.cpp")
    link("sat")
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
