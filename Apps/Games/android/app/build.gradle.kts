import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
}

abstract class SyncGamesLibraryTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val gamesRootDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    private val excludedDirs = setOf(
        "android", ".git", ".github", ".vscode", ".idea", "node_modules", "dist", "build"
    )

    private val defaultOrientations = mapOf(
        "dinorun" to "landscape",
        "flappybird" to "portrait",
        "pacman" to "portrait"
    )

    private val accentPalette = listOf(
        "#06b6d4", "#8b5cf6", "#f59e0b", "#22c55e", "#ef4444", "#38bdf8", "#ec4899", "#f97316"
    )

    @Suppress("UNCHECKED_CAST")
    @TaskAction
    fun sync() {
        val rootDir = gamesRootDir.get().asFile
        val targetDir = File(outputDir.get().asFile, "games")

        // 1. Copy portal files + all game folders (current and future) into assets/games/
        fileSystemOperations.sync {
            from(rootDir) {
                exclude(
                    ".git/**",
                    ".github/**",
                    ".vscode/**",
                    ".idea/**",
                    "node_modules/**",
                    "README.md",
                    "**/README.md",
                    "Methods.txt",
                    "**/Methods.txt",
                    "run_tests.js",
                    "**/run_tests.js",
                    "test_ids.js",
                    "**/test_ids.js",
                    "*.map",
                    "**/*.map",
                    ".DS_Store",
                    "**/.DS_Store"
                )
            }
            into(targetDir)
        }

        // 2. Load existing metadata from games.json (if present) so custom titles/colors/tags are kept.
        val existingByFolder = linkedMapOf<String, MutableMap<String, Any?>>()
        val existingJsonFile = File(rootDir, "games.json")
        if (existingJsonFile.exists()) {
            val parsed = JsonSlurper().parse(existingJsonFile)
            if (parsed is List<*>) {
                for (item in parsed) {
                    if (item is Map<*, *>) {
                        val folder = item["folder"]?.toString()?.trim().orEmpty()
                        if (folder.isNotEmpty()) {
                            val copy = linkedMapOf<String, Any?>()
                            item.forEach { (k, v) -> copy[k.toString()] = v }
                            existingByFolder[folder.lowercase()] = copy
                        }
                    }
                }
            }
        }

        // 3. Auto-discover every game subfolder containing index.html (supports future games automatically!).
        val discoveredFolders = rootDir.listFiles()
            ?.filter { dir ->
                dir.isDirectory &&
                    !dir.name.startsWith(".") &&
                    dir.name.lowercase() !in excludedDirs &&
                    File(dir, "index.html").exists()
            }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()

        val registry = mutableListOf<Map<String, Any?>>()
        val orderedFolders = mutableListOf<File>()

        // Preserve original games.json order first, then append any newly added future games.
        for ((key, _) in existingByFolder) {
            discoveredFolders.firstOrNull { it.name.lowercase() == key }?.let { orderedFolders.add(it) }
        }
        for (dir in discoveredFolders) {
            if (orderedFolders.none { it.name.equals(dir.name, ignoreCase = true) }) {
                orderedFolders.add(dir)
            }
        }

        orderedFolders.forEachIndexed { idx, dir ->
            val folderName = dir.name
            val id = folderName.lowercase().replace(Regex("[^a-z0-9]+"), "")
            val indexFile = File(dir, "index.html")
            val html = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrDefault("")
            val existing = existingByFolder[folderName.lowercase()]

            val entry = linkedMapOf<String, Any?>()
            if (existing != null) {
                entry.putAll(existing)
            }

            entry.putIfAbsent("id", id)
            entry["folder"] = folderName
            entry["playUrl"] = "$folderName/index.html"

            if (entry["title"]?.toString().isNullOrBlank()) {
                val htmlTitle = Regex("<title[^>]*>([^<]+)</title>", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1)?.trim()
                entry["title"] = if (!htmlTitle.isNullOrBlank()) htmlTitle else formatFolderName(folderName)
            }

            if (entry["description"]?.toString().isNullOrBlank()) {
                val metaDesc = Regex(
                    """<meta\s+[^>]*name\s*=\s*["']description["'][^>]*content\s*=\s*["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(html)?.groupValues?.get(1)?.trim()
                entry["description"] = if (!metaDesc.isNullOrBlank()) {
                    metaDesc
                } else {
                    "Play ${entry["title"]} offline inside Games Studio."
                }
            }

            entry.putIfAbsent("genre", "ARCADE GAME")
            entry.putIfAbsent("accentColor", accentPalette[idx % accentPalette.size])
            entry.putIfAbsent("tag", "Offline Ready • Instant Play")

            val logoPath = listOf("logo.svg", "assets/logo.svg", "Images/logo.svg", "logo.png")
                .firstOrNull { File(dir, it).exists() }
            if (entry["logoUrl"] == null || !File(dir, entry["logoUrl"].toString().removePrefix("$folderName/")).exists()) {
                entry["logoUrl"] = if (logoPath != null) "$folderName/$logoPath" else null
            }

            val favPath = listOf("favicon.svg", "favicon.png", "assets/favicon.svg", "Images/favicon.png")
                .firstOrNull { File(dir, it).exists() }
            if (entry["faviconUrl"] == null || !File(dir, entry["faviconUrl"].toString().removePrefix("$folderName/")).exists()) {
                entry["faviconUrl"] = if (favPath != null) "$folderName/$favPath" else null
            }

            // Detect preferred orientation from games.json, HTML meta tag, or defaults.
            val metaOrientation = Regex(
                """<meta\s+[^>]*name\s*=\s*["']games-studio-orientation["'][^>]*content\s*=\s*["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.get(1)?.trim()?.lowercase()
            val resolvedOrientation = (entry["orientation"]?.toString()?.takeIf { it.isNotBlank() }
                ?: metaOrientation
                ?: defaultOrientations[id]
                ?: "auto").lowercase()
            entry["orientation"] = resolvedOrientation

            registry.add(entry)
        }

        val jsonText = JsonOutput.prettyPrint(JsonOutput.toJson(registry))
        File(targetDir, "games.json").writeText(jsonText, Charsets.UTF_8)

        val jsText = """
            /**
             * Games Studio Auto-Generated Registry (Bundled in APK)
             * Total Games: ${registry.size}
             */
            window.GAMES_REGISTRY = $jsonText;
        """.trimIndent()
        File(targetDir, "games-registry.js").writeText(jsText, Charsets.UTF_8)

        logger.lifecycle("Synced ${registry.size} games into APK: ${registry.joinToString { it["title"].toString() }}")
    }

    private fun formatFolderName(name: String): String =
        name.replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .replace(Regex("[_-]+"), " ")
            .trim()
            .replaceFirstChar { it.uppercase() }
}

val appVersionCode = (System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 1)
val appVersionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.0.0"

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
val hasCustomKeystore = !releaseKeystorePath.isNullOrBlank() &&
    File(releaseKeystorePath).exists() &&
    !releaseKeystorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.gamesstudio.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.gamesstudio.app"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        resValue("string", "app_name", "Games Studio")
    }

    signingConfigs {
        if (hasCustomKeystore) {
            create("release") {
                storeFile = File(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (hasCustomKeystore) {
                signingConfigs.getByName("release")
            } else {
                // Fallback to debug signing so direct-download APKs are always signed and installable.
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // Keep WASM uncompressed so Stockfish streaming compilation works quickly offline.
        noCompress += listOf("wasm")
    }
}

androidComponents {
    onVariants { variant ->
        val variantCap = variant.name.replaceFirstChar { it.uppercase() }
        val syncTask = tasks.register<SyncGamesLibraryTask>("syncGamesLibrary$variantCap") {
            gamesRootDir.set(rootProject.projectDir.resolve("games"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(syncTask, SyncGamesLibraryTask::outputDir)
    }
}

tasks.register("exportReleaseApk") {
    group = "distribution"
    description = "Copies the built GamesStudio.apk into app/build/outputs/release-apks/."
    dependsOn("assembleRelease")

    val srcFile = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val destDir = layout.buildDirectory.dir("outputs/release-apks")

    doLast {
        val apk = srcFile.get().asFile
        if (!apk.exists()) {
            throw GradleException("Expected APK not found: ${apk.absolutePath}")
        }
        val outDir = destDir.get().asFile
        outDir.mkdirs()
        val destApk = File(outDir, "GamesStudio.apk")
        apk.copyTo(destApk, overwrite = true)
        logger.lifecycle("Exported ${destApk.name} (${destApk.length() / 1024} KB)")
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.18.0")
}
