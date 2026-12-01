import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
}

group = "app.xrussian"
version = providers.gradleProperty("patchVersion").getOrElse("1.0.1")

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
    options.encoding = "UTF-8"
}

val morpheVersion = "2.3.0"
val morpheSha256 = "e0e49525e1fbe1108d6cfd7398d39e0cd489c58a753e63653c1e8f11a0099757"
val morpheAsset = "morphe-desktop-$morpheVersion-all.jar"
val morpheUrl = "https://github.com/MorpheApp/morphe-desktop/releases/download/v$morpheVersion/$morpheAsset"
val suppliedMorpheJar = providers.gradleProperty("morpheCliJar").map { rootProject.file(it) }
val verifiedMorpheJar = rootProject.layout.buildDirectory.file("morphe/$morpheAsset")

fun sha256(path: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(path.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}

val prepareMorphe = tasks.register("prepareMorphe") {
    group = "build setup"
    description = "Prepare the hash-verified public Morphe Desktop jar as a compile-only API classpath."
    inputs.property("releaseUrl", morpheUrl)
    inputs.property("releaseSha256", morpheSha256)
    inputs.files(suppliedMorpheJar)
    outputs.file(verifiedMorpheJar)

    doLast {
        val target = verifiedMorpheJar.get().asFile
        val supplied = suppliedMorpheJar.orNull
        if (supplied == null && target.isFile && sha256(target) == morpheSha256) return@doLast

        target.parentFile.mkdirs()
        val temporary = Files.createTempFile(target.parentFile.toPath(), "morphe-", ".jar")
        try {
            if (supplied != null) {
                check(supplied.isFile) { "Missing Morphe Desktop jar at $supplied" }
                Files.copy(supplied.toPath(), temporary, StandardCopyOption.REPLACE_EXISTING)
            } else {
                val connection = URI.create(morpheUrl).toURL().openConnection().apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                }
                connection.getInputStream().use { Files.copy(it, temporary, StandardCopyOption.REPLACE_EXISTING) }
            }
            check(sha256(temporary.toFile()) == morpheSha256) { "Morphe Desktop $morpheVersion SHA-256 mismatch" }
            Files.move(temporary, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

val morpheApi = files(verifiedMorpheJar).builtBy(prepareMorphe)
val d8Tool = configurations.create("d8Tool") { isTransitive = false }
dependencies {
    compileOnly(morpheApi)
    testImplementation(morpheApi)
    testImplementation(kotlin("test-junit"))
    // The D8 bundled with SDK build-tools 36 does not support Kotlin 2.4 metadata.
    add(d8Tool.name, "com.android.tools.build:builder:9.1.0")
}

val sdkDir = providers.gradleProperty("androidSdkDir")
    .orElse(providers.environmentVariable("ANDROID_HOME"))
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
val androidJar = sdkDir.map { file("$it/platforms/android-36/android.jar") }

tasks.jar {
    destinationDirectory.set(layout.buildDirectory.dir("morphe/jvm"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val patcherDex = layout.buildDirectory.dir("morphe/patcher")
val compilePatcherDex = tasks.register<JavaExec>("compilePatcherDex") {
    group = "build"
    description = "Compile only this project's patch classes to DEX for the Android patch loader."
    dependsOn(tasks.jar, prepareMorphe)
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    classpath = d8Tool
    mainClass.set("com.android.tools.r8.D8")
    inputs.file(tasks.jar.flatMap { it.archiveFile })
    inputs.file(androidJar)
    inputs.files(morpheApi)
    outputs.dir(patcherDex)

    doFirst {
        val output = patcherDex.get().asFile
        output.mkdirs()
        args("--release", "--min-api", "26", "--lib", androidJar.get().absolutePath,
            "--classpath", verifiedMorpheJar.get().asFile.absolutePath,
            "--output", output.absolutePath, tasks.jar.get().archiveFile.get().asFile.absolutePath)
    }
}

tasks.register<Jar>("buildAndroid") {
    group = "build"
    description = "Build the Morphe patch bundle with a single Android runtime and both loader formats."
    dependsOn(compilePatcherDex, ":extension:buildExtension", tasks.test)
    archiveBaseName.set("x-russian-translation")
    archiveExtension.set("mpp")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(sourceSets.main.get().output)
    from(patcherDex) { include("classes*.dex") }
    from(project(":extension").layout.buildDirectory.file("morphe/extension/classes.dex")) {
        into("extensions")
        rename { "xrt-standalone.mpe" }
    }
    into("META-INF") {
        from(rootProject.file("LICENSE"))
        from(rootProject.file("licenses/morphe-bytecode-NOTICE"))
    }

    val source = providers.gradleProperty("patchSource").getOrElse("")
    manifest.attributes(
        "Name" to "X → Русский · Переводчик",
        "Description" to "Independent Russian translator for X",
        "Version" to project.version.toString(),
        "Source" to source,
        "Website" to source,
        "Author" to "X → Русский contributors",
        "License" to "GPL-3.0-or-later",
        "Patcher-Version" to "2.0.0",
    )
}
