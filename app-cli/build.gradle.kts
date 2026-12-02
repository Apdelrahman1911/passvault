import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
application {
    mainClass.set("com.passvault.cli.PassVaultCliMain")
    applicationName = "passvault"
}
dependencies {
    implementation(project(":core:devtools"))
    implementation(project(":core:crypto"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test.junit)
}

distributions.main {
    contents {
        from(tasks.startScripts) {
            into("bin")
            rename("passvault(.*)", "passvault-cli$1")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}
