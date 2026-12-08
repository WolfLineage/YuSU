plugins {
    alias(libs.plugins.agp.app) apply false
    alias(libs.plugins.kotlin) apply false
    alias(libs.plugins.compose.compiler) apply false
}

extra["androidMinSdkVersion"] = 31
extra["androidTargetSdkVersion"] = 37
extra["androidCompileSdkVersion"] = 37
extra["androidCompileSdkVersionMinor"] = 2
extra["androidBuildToolsVersion"] = "37.0.0"
extra["androidCompileNdkVersion"] = libs.versions.ndk.get()
extra["androidSourceCompatibility"] = JavaVersion.VERSION_21
extra["androidTargetCompatibility"] = JavaVersion.VERSION_21
// Semantic base version for the current development cycle; bump according to actual
// scope of changes (e.g. patch 3.5.4, minor 3.6.0) rather than rigid multiples of 100.
val managerBaseVersionName = "3.5.8"

extra["managerVersionCode"] = getVersionCode()
extra["managerVersionName"] = getVersionName()

// Dynamic monotonic versionCode: 32500 + git commit count (e.g. 32500 + 2852 = 35352).
// Stays strictly above the previous 35300 release while incrementing automatically with
// every commit instead of using rigid multiples of 100.
fun gitOutput(vararg args: String): String? = runCatching {
    val repoRoot = rootDir.parentFile ?: rootDir
    val proc = ProcessBuilder(listOf("git") + args)
        .directory(repoRoot)
        .redirectErrorStream(true)
        .start()
    val out = proc.inputStream.bufferedReader().use { it.readText().trim() }
    if (proc.waitFor() == 0 && out.isNotEmpty()) out else null
}.getOrNull()

fun getVersionCode(): Int {
    val count = gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull()
    return if (count != null) 32500 + count else 35352
}

fun getVersionName(): String {
    val exactTag = gitOutput("describe", "--tags", "--exact-match", "HEAD")
    if (exactTag != null) {
        return exactTag.removePrefix("v")
    }
    val shortSha = gitOutput("rev-parse", "--short=8", "HEAD")
    return if (shortSha != null) "$managerBaseVersionName-g$shortSha" else managerBaseVersionName
}
