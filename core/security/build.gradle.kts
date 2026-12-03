import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        withHostTest { }
        namespace = "com.passvault.core.security"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        getByName("desktopMain").kotlin.srcDir("src/jvmSharedMain/kotlin")
        getByName("androidMain").kotlin.srcDir("src/jvmSharedMain/kotlin")
        val commonMain = getByName("commonMain") {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
                api(libs.okio)
                api(project(":core:crypto"))
                api(project(":core:domain"))
            }
        }

        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
