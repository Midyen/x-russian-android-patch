plugins {
    `java-library`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

val sdkDir = providers.gradleProperty("androidSdkDir")
    .orElse(providers.environmentVariable("ANDROID_HOME"))
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
val androidJar = sdkDir.map { file("$it/platforms/android-36/android.jar") }
val d8Tool = configurations.create("d8Tool") { isTransitive = false }

dependencies {
    compileOnly(files(androidJar))
    add(d8Tool.name, "com.android.tools.build:builder:9.1.0")
}

tasks.compileJava {
    options.release.set(11)
    options.encoding = "UTF-8"
}

tasks.jar {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val extensionDex = layout.buildDirectory.dir("morphe/extension")
tasks.register<JavaExec>("buildExtension") {
    group = "build"
    description = "Compile the isolated Android runtime to one DEX file for Morphe."
    dependsOn(tasks.jar)
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    classpath = d8Tool
    mainClass.set("com.android.tools.r8.D8")
    inputs.file(tasks.jar.flatMap { it.archiveFile })
    inputs.file(androidJar)
    outputs.dir(extensionDex)

    doFirst {
        val output = extensionDex.get().asFile
        output.mkdirs()
        args("--release", "--min-api", "29", "--lib", androidJar.get().absolutePath,
            "--output", output.absolutePath, tasks.jar.get().archiveFile.get().asFile.absolutePath)
    }
    doLast {
        val dex = extensionDex.get().asFile.listFiles { file -> file.extension == "dex" }.orEmpty()
        check(dex.size == 1 && dex.single().name == "classes.dex") { "Morphe extension must contain exactly one DEX file" }
    }
}
