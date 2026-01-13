@file:Suppress("UnstableApiUsage")

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal   // <-- ADD THIS LINE
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.GradleException
import java.io.File
import java.security.MessageDigest

class RunHytalePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        // MUST match root: runHytale { ... }
        val ext = project.extensions.create("runHytale", HytaleRunExtension::class.java, project)

        // Use the simplest registration style to avoid Kotlin DSL type inference issues
        project.tasks.create("runServer", RunHytaleTask::class.java).apply {
            group = "hytale"
            description = "Runs the Hytale server in a sandbox and copies the plugin jar if present."

            serverDir.set(ext.serverDir)
            serverJarRelativePath.set(ext.serverJarRelativePath)
            pluginJar.set(ext.pluginJar)
        }
    }
}

open class HytaleRunExtension(project: Project) {
    val serverDir: Property<String> = project.objects.property(String::class.java)

    // Relative to serverDir/Server/
    val serverJarRelativePath: Property<String> =
        project.objects.property(String::class.java).convention("HytaleServer.jar")

    /**
     * Where the built plugin jar should be.
     * You can override in root build.gradle.kts if you want.
     */
    val pluginJar: RegularFileProperty =
        project.objects.fileProperty().convention(
            project.layout.buildDirectory.file("libs/${project.name}-${project.version}.jar")
        )
}

abstract class RunHytaleTask : DefaultTask() {

    @get:Input
    abstract val serverDir: Property<String>

    @get:Input
    abstract val serverJarRelativePath: Property<String>

    // IMPORTANT: DO NOT mark as @InputFile. We don't want Gradle validation to fail if it doesn't exist.
    @get:Internal
    abstract val pluginJar: RegularFileProperty

    @TaskAction
    fun runServer() {
        val srcRoot = project.file(serverDir.get()).canonicalFile
        if (!srcRoot.exists() || !srcRoot.isDirectory) {
            throw GradleException("serverDir is not a directory: ${srcRoot.absolutePath}")
        }

        val srcServerDir = File(srcRoot, "Server")
        val srcAssetsDir = File(srcRoot, "HytaleAssets")

        val srcJar = File(srcServerDir, serverJarRelativePath.get())
        if (!srcJar.exists()) {
            throw GradleException("Server jar not found: ${srcJar.absolutePath}")
        }

        // Fingerprint: only use jar + assets manifest timestamps (fast + stable)
        val manifest = File(srcAssetsDir, "manifest.json")
        val fingerprint = buildString {
            appendLine(srcJar.absolutePath)
            appendLine(srcJar.length())
            appendLine(srcJar.lastModified())
            appendLine(srcAssetsDir.exists())
            appendLine(manifest.exists())
            if (manifest.exists()) {
                appendLine(manifest.length())
                appendLine(manifest.lastModified())
            }
        }

        val sandboxKey = sha1Hex(fingerprint).take(12)
        val sandboxRoot = File(project.layout.buildDirectory.get().asFile, "hytale-sandbox/$sandboxKey")
        val stamp = File(sandboxRoot, ".stamp")

        val forceSync = project.hasProperty("forceSync")
        val needSync = forceSync || !stamp.exists() || stamp.readText() != fingerprint

        if (needSync) {
            logger.lifecycle("Sandbox missing/outdated. Syncing into: ${sandboxRoot.absolutePath}")
            syncDir(srcRoot, sandboxRoot, ignoreNames = setOf(".gradle", "build"))
            stamp.parentFile.mkdirs()
            stamp.writeText(fingerprint)
            logger.lifecycle("Sandbox sync complete")
        } else {
            logger.lifecycle("Sandbox up-to-date — skipping sync: ${sandboxRoot.absolutePath}")
        }

        // Copy plugin jar if it exists
        val pluginFile = pluginJar.orNull?.asFile
        if (pluginFile != null && pluginFile.exists()) {
            val pluginsDir = File(sandboxRoot, "plugins")
            pluginsDir.mkdirs()
            val dst = File(pluginsDir, pluginFile.name)
            pluginFile.copyTo(dst, overwrite = true)

            // REMOVE THIS LINE (can also trigger Negative time depending on source timestamp)
            // dst.setLastModified(pluginFile.lastModified())

            logger.lifecycle("Plugin copied to: ${dst.absolutePath}")
        } else {
            logger.lifecycle("No plugin jar found yet (ok). Looked for: ${pluginFile?.absolutePath}")
        }

        val sandboxServerDir = File(sandboxRoot, "Server")
        val sandboxJar = File(sandboxServerDir, serverJarRelativePath.get())
        if (!sandboxJar.exists()) {
            throw GradleException("Sandbox server jar missing: ${sandboxJar.absolutePath} (try -PforceSync)")
        }

        logger.lifecycle("Starting Hytale server in new console window...")

        val javaArgs = mutableListOf<String>()

        if (project.hasProperty("debug")) {
            javaArgs += "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=5005"
            logger.lifecycle("Debug enabled on port 5005")
        }

        val extraJvmArgs = (project.findProperty("jvmArgs") as? String)
            ?.split(';')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        javaArgs += extraJvmArgs
        javaArgs += listOf("-jar", sandboxJar.name)

        // Build the command for the new console window
        val command = "java ${javaArgs.joinToString(" ")}"
        
        // On Windows, use cmd /c start to open a new console window
        val isWindows = System.getProperty("os.name").lowercase().contains("windows")
        
        val args = if (isWindows) {
            listOf("cmd", "/c", "start", "cmd", "/k", command)
        } else {
            // On Unix-like systems, try to detect the terminal emulator
            listOf("sh", "-c", "xterm -e \"$command\" || gnome-terminal -- bash -c \"$command; exec bash\" || konsole -e \"$command\" || $command")
        }

        val pb = ProcessBuilder(args)
            .directory(sandboxServerDir)

        pb.start()
        
        logger.lifecycle("Server launched in separate console window")
        logger.lifecycle("Close the console window to stop the server")
    }

    private fun syncDir(src: File, dst: File, ignoreNames: Set<String>) {
        dst.mkdirs()
        val kids = src.listFiles() ?: return
        for (s in kids) {
            if (s.name in ignoreNames) continue
            val d = File(dst, s.name)
            if (s.isDirectory) {
                syncDir(s, d, ignoreNames)
            } else {
                val copy =
                    !d.exists() ||
                        d.length() != s.length() ||
                        d.lastModified() != s.lastModified()
                if (copy) {
                    d.parentFile?.mkdirs()
                    s.copyTo(d, overwrite = true)
                }
            }
        }
    }

    private fun sha1Hex(text: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}







