plugins { application }

dependencies {
    implementation("com.tencent.tinker:tinker-patch-lib:1.9.15.5")
    testImplementation("junit:junit:4.13.2")
}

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
