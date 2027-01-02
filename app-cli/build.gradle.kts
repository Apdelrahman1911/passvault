import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.security.MessageDigest
import java.util.Properties

plugins {
    kotlin("jvm")
    application
}

val versionProps = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}
val cliReleaseVersion = providers.gradleProperty("passvault.versionName").orNull
    ?.takeIf { it.isNotBlank() }
    ?: versionProps.getProperty("VERSION_NAME", "1.0.0")
version = cliReleaseVersion

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
application {
    mainClass.set("com.passvault.cli.PassVaultCliMain")
    applicationName = "passvault"
    applicationDefaultJvmArgs = listOf("-Dpassvault.app.version=$cliReleaseVersion")
}
dependencies {
    implementation(project(":core:devtools"))
    implementation(project(":core:crypto"))
    implementation(project(":core:mcp"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":core:database"))
    testImplementation(project(":core:domain"))
    testImplementation(libs.room.runtime)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

val primaryScripts = tasks.named<CreateStartScripts>("startScripts")
val cliScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    applicationName = "passvault-cli"
    mainClass.set(application.mainClass)
    outputDir = layout.buildDirectory.dir("scripts-cli").get().asFile
    classpath = files(primaryScripts.map { it.classpath })
    defaultJvmOpts = application.applicationDefaultJvmArgs
}
val mcpScripts = tasks.register<CreateStartScripts>("mcpStartScripts") {
    applicationName = "passvault-mcp"
    mainClass.set("com.passvault.core.mcp.PassVaultMcpMain")
    outputDir = layout.buildDirectory.dir("scripts-mcp").get().asFile
    classpath = files(primaryScripts.map { it.classpath })
    defaultJvmOpts = application.applicationDefaultJvmArgs
}

distributions.main {
    distributionBaseName.set("passvault-cli")
    contents {
        from(cliScripts) {
            into("bin")
            filePermissions { unix("rwxr-xr-x") }
        }
        from(mcpScripts) {
            into("bin")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
}

tasks.withType<Test>().configureEach {
    providers.systemProperty("passvault.mcp.bin").orNull?.let { configuredBin ->
        systemProperty("passvault.mcp.bin", configuredBin)
    }
    providers.systemProperty("passvault.cli.bin").orNull?.let { configuredBin ->
        systemProperty("passvault.cli.bin", configuredBin)
    }
}

tasks.named<Tar>("distTar") {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.named<Zip>("distZip") {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

abstract class PackageCliReleaseTask : DefaultTask() {
    @get:Input
    abstract val releaseVersion: Property<String>

    @get:InputFile
    abstract val tarArchive: RegularFileProperty

    @get:InputFile
    abstract val zipArchive: RegularFileProperty

    @get:InputDirectory
    abstract val installDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun packageAndVerify() {
        val releaseDir = outDir.get().asFile.apply { mkdirs() }
        val archives = listOf(tarArchive.get().asFile, zipArchive.get().asFile)
        val checksums = archives.map { src ->
            val dest = File(releaseDir, src.name)
            src.copyTo(dest, overwrite = true)
            val sha = MessageDigest.getInstance("SHA-256").digest(dest.readBytes())
                .joinToString("") { "%02x".format(it) }
            "$sha  ${dest.name}"
        }
        File(releaseDir, "passvault-cli-${releaseVersion.get()}.sha256")
            .writeText(checksums.joinToString("\n") + "\n")

        val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        val launcher = File(installDir.get().asFile, if (isWindows) "bin/passvault-cli.bat" else "bin/passvault-cli")
        check(launcher.isFile) { "Missing installed passvault-cli launcher at $launcher" }
        val command = if (isWindows) {
            listOf("cmd.exe", "/c", launcher.absolutePath, "status", "--json")
        } else {
            listOf(launcher.absolutePath, "status", "--json")
        }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val exitCode = process.waitFor()
        check(exitCode == 0 && output.contains("locked")) {
            "passvault-cli smoke test failed (exit=$exitCode, output=$output)"
        }
        val mcpLauncher = File(installDir.get().asFile, if (isWindows) "bin/passvault-mcp.bat" else "bin/passvault-mcp")
        check(mcpLauncher.isFile) { "Missing installed passvault-mcp launcher at $mcpLauncher" }
        val mcpCmd = if (isWindows) {
            listOf("cmd.exe", "/c", mcpLauncher.absolutePath, "--version")
        } else {
            listOf(mcpLauncher.absolutePath, "--version")
        }
        val mcpProc = ProcessBuilder(mcpCmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val mcpOut = mcpProc.inputStream.bufferedReader().readText().trim()
        val mcpExit = mcpProc.waitFor()
        check(mcpExit == 0 && mcpOut.startsWith("passvault-mcp")) {
            "passvault-mcp smoke test failed (exit=$mcpExit, output=$mcpOut)"
        }
    }
}

tasks.register<PackageCliReleaseTask>("packageCliRelease") {
    group = "distribution"
    description =
        "Package deterministic passvault-cli tar.gz/zip release archives, " +
            "SHA-256 manifest, and smoke-verify the launcher."
    dependsOn("distTar", "distZip", "installDist")
    releaseVersion.set(cliReleaseVersion)
    tarArchive.set(tasks.named<Tar>("distTar").flatMap { it.archiveFile })
    zipArchive.set(tasks.named<Zip>("distZip").flatMap { it.archiveFile })
    installDir.set(layout.buildDirectory.dir("install/passvault-cli"))
    outDir.set(layout.buildDirectory.dir("cli-release"))
}
