plugins {
    id("indextranslator.native")
}

kotlin {
    sourceSets {
        nativeMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.io.core)
            api(libs.atomicfu)
            implementation(libs.ktor.http)
        }
        nativeTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
