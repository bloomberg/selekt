/*
 * Copyright 2020 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import de.undercouch.gradle.tasks.download.Download
import de.undercouch.gradle.tasks.download.Verify
import java.util.Locale
import java.util.Properties

plugins {
    id("com.bloomberg.selekt.build-logic")
    base
    alias(libs.plugins.undercouch.download)
}

repositories {
    mavenCentral()
}

val opensslProperties = Properties().apply {
    file("openssl.properties").inputStream().use(::load)
}

fun Project.openSslVersion() = opensslProperties.getProperty("openssl.version")

val openSslBaseUrl = "https://www.openssl.org/source"
fun Project.openSslUrl() = "$openSslBaseUrl/openssl-${openSslVersion()}.tar.gz"
fun Project.openSslPgpUrl() = "$openSslBaseUrl/openssl-${openSslVersion()}.tar.gz.asc"

val archive: Provider<RegularFile> = layout.buildDirectory.file("tmp/openssl-${openSslVersion()}.tar.gz")
val archivePgp: Provider<RegularFile> = layout.buildDirectory.file("tmp/openssl-${openSslVersion()}.tar.gz.asc")
val openSslSourceFiles = tarTree(archive).matching { exclude("**/*.pem") }

tasks.register<Download>("downloadOpenSslPgp") {
    val url = openSslPgpUrl()
    src(url)
    dest(archivePgp)
    onlyIfModified(true)
    overwrite(false)
    inputs.property("url", url)
    outputs.files(archivePgp)
    finalizedBy("verifyOpenSslPgpChecksum")
    mustRunAfter("clean")
}

tasks.register<Download>("downloadOpenSsl") {
    val url = openSslUrl()
    src(url)
    dest(archive)
    overwrite(false)
    inputs.property("url", url)
    outputs.files(archive)
    dependsOn("downloadOpenSslPgp")
    finalizedBy("verifyOpenSslChecksum", "verifyOpenSslSignature")
    mustRunAfter("clean")
}

tasks.register<Verify>("verifyOpenSslPgpChecksum") {
    src(archivePgp.get().asFile)
    algorithm("SHA-256")
    checksum(opensslProperties.getProperty("openssl.pgp.sha256"))
}

tasks.register<Verify>("verifyOpenSslChecksum") {
    src(archive.get().asFile)
    algorithm("SHA-256")
    checksum(opensslProperties.getProperty("openssl.sha256"))
}

tasks.register<Exec>("verifyOpenSslSignature") {
    val gpgHome = layout.buildDirectory.dir("tmp/gpg-home").get().asFile
    val signingKeyring = file("openssl.gpg")
    inputs.files(archivePgp, archive, signingKeyring)
    val gpgHomePath = gpgHome.absolutePath.toMsysPath()
    val pgpPath = archivePgp.get().asFile.absolutePath.toMsysPath()
    val archivePath = archive.get().asFile.absolutePath.toMsysPath()
    doFirst {
        gpgHome.mkdirs()
        gpgHome.resolve("trustdb.gpg").createNewFile()
        signingKeyring.copyTo(gpgHome.resolve("pubring.kbx"), overwrite = true)
    }
    commandLine(
        "gpg", "--batch", "--no-auto-key-retrieve", "--homedir", gpgHomePath,
        "--verify", pgpPath, archivePath
    )
}

fun String.toMsysPath(): String = if (length >= 2 && this[1] == ':') {
    "/${this[0].lowercaseChar()}${substring(2).replace('\\', '/')}"
} else {
    this
}

fun openSslWorkingDir(target: String): Provider<Directory> = archive.run {
    layout.buildDirectory.dir("generated/$target/${get().asFile.name.substringBefore(".tar.gz")}")
}

arrayOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64").forEach { abi ->
    val titleCaseName = abi.replaceFirstChar(Char::uppercaseChar)
    val removeStaleTask = tasks.register<RemoveStaleOpenSslSources>("removeStaleOpenSsl$titleCaseName") {
        generatedTargetDirectory.set(layout.buildDirectory.dir("generated/$abi"))
        expectedDirectoryName.set("openssl-${openSslVersion()}")
    }
    tasks.register<Copy>("unpackOpenSsl$titleCaseName") {
        from(openSslSourceFiles)
        into(layout.buildDirectory.dir("generated/$abi"))
        dependsOn("downloadOpenSsl", removeStaleTask)
    }

    val library = layout.buildDirectory.file("libs/$abi/libcrypto.a")
    val buildOpenSsl = tasks.register<Exec>("buildOpenSsl$titleCaseName") {
        dependsOn("unpackOpenSsl$titleCaseName")
        inputs.file("$projectDir/build_libraries.sh")
        inputs.property("version", openSslVersion())
        val workingDirFile = openSslWorkingDir(abi).get().asFile
        outputs.files(fileTree("$workingDirFile/include") { include("**/*.h") })
            .withPropertyName("headers")
        outputs.file(library).withPropertyName("libcrypto")
        outputs.cacheIf { true }
        workingDir(projectDir)
        commandLine("./build_libraries.sh")
        args(
            archive.run { layout.buildDirectory.file("generated" +
                "/$abi/${get().asFile.name.substringBefore(".tar.gz")}")
            }.get().asFile.path,
            abi,
            21
        )
        logging.captureStandardOutput(LogLevel.INFO)
    }
    tasks.register<VerifyOpenSslArtifacts>("assemble$titleCaseName") {
        dependsOn(buildOpenSsl)
        expectedVersion.set(openSslVersion())
        versionHeader.set(openSslWorkingDir(abi).map { it.file("include/openssl/opensslv.h") })
        this.library.set(library)
        manifest.set(layout.buildDirectory.file("manifests/$abi/openssl-build.properties"))
    }
}

tasks.register("assembleAndroid") {
    arrayOf("Armeabi-v7a", "Arm64-v8a", "X86", "X86_64").forEach {
        dependsOn("assemble$it")
    }
}

fun osName() = System.getProperty("os.name").lowercase(Locale.US).run {
    when {
        startsWith("mac") -> "darwin"
        startsWith("windows") -> "windows"
        else -> replace("\\s+", "_")
    }
}

fun targetIdentifier() = "${osName()}-${System.getProperty("os.arch")}".let {
    if (System.getenv("SELEKT_LIBC") == "musl") { "$it-musl" } else { it }
}

val isWindowsArm64 = osName() == "windows" && Regex("(?i)aarch64|arm64").containsMatchIn(
    System.getProperty("os.arch")
)

val openSslWorkingDir: Provider<Directory> = openSslWorkingDir(targetIdentifier())
val hostCryptoExtension = if (isWindowsArm64) { ".lib" } else { ".a" }
val removeStaleOpenSslHost = tasks.register<RemoveStaleOpenSslSources>("removeStaleOpenSslHost") {
    generatedTargetDirectory.set(layout.buildDirectory.dir("generated/${targetIdentifier()}"))
    expectedDirectoryName.set("openssl-${openSslVersion()}")
}

// FIXME Some of the host building logic parallels Android's above. Re-purpose?
tasks.register<Copy>("unpackOpenSslHost") {
    from(openSslSourceFiles)
    into(layout.buildDirectory.dir("generated/${targetIdentifier()}"))
    dependsOn("downloadOpenSsl", removeStaleOpenSslHost)
    mustRunAfter("clean")
    val configureFile = File(openSslWorkingDir.get().asFile, "Configure")
    onlyIf("OpenSSL source tree is not already unpacked") {
        !configureFile.isFile
    }
}

tasks.register<Exec>("configureHost") {
    dependsOn("unpackOpenSslHost")
    inputs.property("target", targetIdentifier())
    inputs.property("version", openSslVersion())
    val openSslWorkingDir = openSslWorkingDir.get().asFile
    workingDir(openSslWorkingDir)
    val configurationMarker = File(openSslWorkingDir, ".selekt-configured")
    outputs.file(configurationMarker)
        .withPropertyName("configure")
    outputs.cacheIf { false }
    val configArgs = listOf(
        "-fPIC",
        "-fstack-protector-all",
        "no-idea", "no-camellia", "no-seed", "no-bf", "no-blake2", "no-cast", "no-rc2", "no-rc4", "no-rc5",
        "no-md2", "no-rmd160", "no-md4", "no-ecdh", "no-sock",
        "no-ssl", "no-ssl3", "no-ssl3-method",
        "no-tls", "no-tls1", "no-tls1-method", "no-tls1_1", "no-tls1_1-method", "no-tls1_2", "no-tls1_2-method", "no-tls1_3",
        "no-chacha", "no-des", "no-dh", "no-dsa", "no-ec", "no-ecdsa", "no-ec2m", "no-ocb",
        "no-dtls", "no-nextprotoneg", "no-poly1305", "no-rfc3779", "no-whirlpool",
        "no-scrypt", "no-srp", "no-mdc2", "no-engine", "no-ts", "no-sse2", "no-sm2", "no-sm3",
        "no-sm4", "no-ocsp", "no-srtp", "no-shared", "no-comp", "no-ct", "no-cms",
        "no-capieng", "no-deprecated", "no-autoerrinit", "no-stdio", "no-ui-console", "no-filenames"
    )
    inputs.property("configureArgs", configArgs)
    if (osName() == "windows") {
        if (isWindowsArm64) {
            val strawberryPerl = System.getenv("STRAWBERRY_PERL")
                ?: "C:/Strawberry/perl/bin/perl.exe"
            commandLine(strawberryPerl, "Configure", "VC-WIN64-ARM", *configArgs.toTypedArray())
        } else {
            val msys2Bash = "C:/msys64/usr/bin/bash.exe"
            val workDir = openSslWorkingDir.absolutePath.replace('\\', '/')
            commandLine(
                msys2Bash,
                "-l",
                "-c",
                "cd '$workDir' && perl Configure mingw64 ${configArgs.joinToString(" ")}"
            )
        }
    } else {
        commandLine("./config")
        args(configArgs)
    }
    doLast {
        configurationMarker.writeText(configArgs.joinToString(separator = "\n", postfix = "\n"))
    }
}

tasks.register<Exec>("makeHost") {
    dependsOn("configureHost")
    // OpenSSL tracks its in-place build; Gradle's stale-output cleanup would delete restored headers.
    doNotTrackState("OpenSSL makefiles track changes in the shared source and build tree")
    inputs.property("target", targetIdentifier())
    inputs.property("version", openSslVersion())
    workingDir(openSslWorkingDir)
    val openSslWorkingDir = openSslWorkingDir.get().asFile
    inputs.files("$openSslWorkingDir/Makefile", "$openSslWorkingDir/configdata.pm")
        .withPropertyName("configureOutputs")
    outputs.files("$openSslWorkingDir/libcrypto$hostCryptoExtension")
        .withPropertyName("libcrypto$hostCryptoExtension")
    outputs.files(fileTree("$openSslWorkingDir/include") { include("**/*.h") })
        .withPropertyName("headers")
    outputs.cacheIf { false }
    if (osName() == "windows") {
        if (isWindowsArm64) {
            commandLine("nmake")
        } else {
            environment("PATH", "C:\\msys64\\usr\\bin;${System.getenv("PATH")}")
            commandLine("mingw32-make")
        }
    } else {
        commandLine("make")
    }
    args("build_libs")
    logging.captureStandardOutput(LogLevel.INFO)
}

val hostLibrary = layout.buildDirectory.file("libs/${targetIdentifier()}/libcrypto$hostCryptoExtension")
val copyOpenSslHost = tasks.register<Copy>("copyOpenSslHost") {
    dependsOn("makeHost")
    inputs.property("target", targetIdentifier())
    inputs.property("version", openSslVersion())
    val outputDir = layout.buildDirectory.dir("libs/${targetIdentifier()}")
    outputs.dir(outputDir).withPropertyName("libs")
    outputs.cacheIf { false }
    val openSslWorkingDir = openSslWorkingDir.get().asFile
    from(fileTree(openSslWorkingDir) {
        include("**/libcrypto$hostCryptoExtension")
    })
    into(outputDir)
}

tasks.register<VerifyOpenSslArtifacts>("assembleHost") {
    dependsOn(copyOpenSslHost)
    expectedVersion.set(openSslVersion())
    versionHeader.set(openSslWorkingDir.map { it.file("include/openssl/opensslv.h") })
    library.set(hostLibrary)
    manifest.set(layout.buildDirectory.file("manifests/${targetIdentifier()}/openssl-build.properties"))
}
