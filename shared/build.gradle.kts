import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    android {
        withHostTest { }
        namespace = "com.passvault.shared"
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

    val iosTargets = listOf(
        iosArm64(),
        iosSimulatorArm64(),
    )

    iosTargets.forEach { target ->
        target.binaries.framework {
            baseName = "PassVaultShared"
            isStatic = true
            binaryOption("bundleId", "com.passvault.shared")
        }
    }

    sourceSets {
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmSharedMain/kotlin")
            dependencies { implementation(project(":core:devtools")) }
        }
        getByName("androidMain").kotlin.srcDir("src/jvmSharedMain/kotlin")
        val commonMain = getByName("commonMain") {
            dependencies {
                // Compose
                implementation(libs.compose.runtime)
                implementation(libs.compose.ui)
                implementation(libs.compose.foundation)
                implementation(libs.compose.material3)
                implementation(libs.compose.components.resources)

                // Navigation 3
                implementation(libs.navigation3.runtime)
                implementation(libs.navigation3.ui)
                implementation(libs.lifecycle.viewmodel.navigation3)

                // Koin
                implementation(libs.koin.core)
                implementation(libs.koin.compose)
                implementation(libs.koin.compose.viewmodel)

                // Public supertypes used by the composition root.
                implementation(libs.lifecycle.viewmodel)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.room.runtime)

                // Coroutines
                implementation(libs.kotlinx.coroutines.core)

                // Core modules
                api(project(":core:domain"))
                api(project(":core:database"))
                api(project(":core:crypto"))
                api(project(":core:security"))
                api(project(":core:designsystem"))
                api(project(":core:navigation"))
                api(project(":core:otp"))
                implementation(project(":core:interchange"))
                implementation(project(":core:passkeys"))
                implementation(project(":core:sync"))

                // Feature modules
                api(project(":feature:onboarding"))
                api(project(":feature:unlock"))
                api(project(":feature:vault"))
                api(project(":feature:credential"))
                api(project(":feature:generator"))
                api(project(":feature:health"))
                api(project(":feature:settings"))
                api(project(":feature:backup"))
            }
        }

        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.assertk)
                implementation(libs.turbine)
                implementation(libs.koin.test)
                implementation(project(":core:testing"))
            }
        }
    }
}
