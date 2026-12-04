import org.gradle.jvm.application.tasks.CreateStartScripts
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

val primaryScripts = tasks.named<CreateStartScripts>("startScripts")
val cliScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    applicationName = "passvault-cli"
    mainClass.set(application.mainClass)
    outputDir = layout.buildDirectory.dir("scripts-cli").get().asFile
    classpath = files(primaryScripts.map { it.classpath })
    defaultJvmOpts = application.applicationDefaultJvmArgs
}

distributions.main {
    contents {
        from(cliScripts) {
            into("bin")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}
