plugins { application }

dependencies {
    implementation("com.tencent.tinker:tinker-patch-lib:1.9.15.5")
    testImplementation("junit:junit:4.13.2")
}

// dexlib2 and Guava are Tinker runtime dependencies. Reuse those exact
// versions to inspect the DEX files without adding an application dependency.
sourceSets.main { compileClasspath += configurations.runtimeClasspath.get() }
sourceSets.test { compileClasspath += configurations.runtimeClasspath.get() }

application { mainClass.set("com.anki.loomi.patcher.PatchGenerator") }

tasks.run {
    maxHeapSize = "1g"
    for (name in listOf("baseLoader", "currentLoader")) {
        systemProperty(name, providers.gradleProperty(name).orNull.orEmpty())
    }
    setArgs(listOf("oldApk", "newApk", "output").map { providers.gradleProperty(it).orNull.orEmpty() })
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:all")
}

// Read-only validation has no dependency on the patch generation task.
tasks.register<JavaExec>("auditPatch") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.anki.loomi.patcher.PatchAudit")
    maxHeapSize = "1300m"
    setArgs(listOf("baseFolder", "patchFile", "targetApk", "baseId", "registrars")
        .map { providers.gradleProperty(it).orNull.orEmpty() })
}
