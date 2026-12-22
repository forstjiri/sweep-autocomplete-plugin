package dev.sweep.assistant.services

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import dev.sweep.assistant.settings.SweepSettings
import org.jetbrains.plugins.terminal.ShellTerminalWidget
import kotlinx.coroutines.*
import org.jetbrains.plugins.terminal.TerminalToolWindowFactory
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Outcome of a [LocalAutocompleteServerManager.startServerInTerminal] attempt. */
enum class TerminalStartResult {
    /** The server was already healthy; nothing was started. */
    ALREADY_HEALTHY,
    /** An external server is configured; no internal server can be started. */
    EXTERNAL_SERVER,
    /** A previous start is still inside its cooldown window. */
    START_IN_FLIGHT,
    /** The llama-server command could not be resolved (binary or model missing). */
    COMMAND_UNRESOLVED,
    /** The start command was scheduled into the terminal tab. */
    STARTED,
}

@Service(Service.Level.APP)
class LocalAutocompleteServerManager : Disposable {
    companion object {
        private val logger = Logger.getInstance(LocalAutocompleteServerManager::class.java)
        private const val DEFAULT_PORT = 8081
        private const val HEALTH_CHECK_TIMEOUT_MS = 3000L
        private const val HEALTH_CHECK_INTERVAL_MS = 10_000L
        private const val TERMINAL_START_COOLDOWN_MS = 30_000L
        private const val MISSING_LLAMA_NOTICE_COOLDOWN_MS = 60_000L
        private const val TERMINAL_TAB_NAME = "Vulcan Sweep Server"

        fun getInstance(): LocalAutocompleteServerManager =
            ApplicationManager.getApplication().getService(LocalAutocompleteServerManager::class.java)

        /**
         * Performance/compat flags shared by all platforms. Pure function of the
         * probed `--help` text and settings so it is unit-testable.
         *
         * - `-ngl 999` offloads all layers (llama.cpp clamps to the layer count;
         *   `-ngl -1` is not understood by older builds).
         * - `--parallel 1` keeps one decoding slot so every request reuses the
         *   same KV cache instead of rotating across cold slots.
         * - `-fa <mode>` flash attention (builds without a value argument get the
         *   boolean form unless the mode is "off").
         * - `-c <n>` explicit KV context size; 0 omits the flag.
         * - `--cache-reuse 256` salvages the shared KV prefix when the prompt tail
         *   shifts between keystrokes.
         * - n-gram speculative decoding flags depend on the build generation.
         */
        fun buildLlamaServerFlags(
            help: String,
            flashAttentionMode: String = "on",
            contextSize: Int = 0,
        ): List<String> {
            val args = mutableListOf("-ngl", "999")
            if (help.contains("--parallel")) {
                args += listOf("--parallel", "1")
            }
            when {
                help.contains("--flash-attn") && help.contains("on|off|auto") ->
                    args += listOf("-fa", if (flashAttentionMode in setOf("on", "auto", "off")) flashAttentionMode else "on")
                help.contains("--flash-attn") && flashAttentionMode != "off" -> args += listOf("-fa")
            }
            if (contextSize > 0) {
                args += listOf("-c", contextSize.toString())
            }
            if (help.contains("--cache-reuse")) {
                args += listOf("--cache-reuse", "256")
            }
            when {
                help.contains("--spec-ngram-mod-n-match") -> {
                    args += listOf("--spec-type", "ngram-mod")
                }
                help.contains("--spec-ngram-size-n") -> {
                    args += listOf(
                        "--spec-type", "ngram-mod",
                        "--spec-ngram-size-n", "24",
                        "--draft-min", "48",
                        "--draft-max", "64",
                    )
                }
            }
            return args
        }

        /** Renders a bash command that resolves the model file into `$MODEL_PATH`. */
        fun bashModelResolutionCommand(repoDirName: String, filename: String, sweepCachePath: String): String =
            "MODEL_PATH=\$(find ~/.cache/huggingface/hub/models--$repoDirName -name '$filename' 2>/dev/null | head -1); " +
                "[ -z \"\$MODEL_PATH\" ] && MODEL_PATH=\"$sweepCachePath\""

        /** Renders a PowerShell command that resolves the model file into `$MODEL_PATH`. */
        fun windowsModelResolutionCommand(repoDirName: String, filename: String, sweepCachePath: String): String =
            "\$MODEL_PATH = Get-ChildItem \"\$env:USERPROFILE\\.cache\\huggingface\\hub\\models--$repoDirName\" -Recurse -Filter '$filename' " +
                "-ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName; " +
                "if (-not \$MODEL_PATH) { \$MODEL_PATH = '$sweepCachePath' }"

        /**
         * PowerShell one-liner that downloads the model GGUF: `hf` CLI when
         * available, otherwise a plain `curl.exe` into the Sweep models cache.
         */
        fun windowsModelDownloadCommand(repo: String, filename: String, destDir: String): String {
            val hfCliCmd = "hf download $repo $filename"
            val url = "https://huggingface.co/$repo/resolve/main/$filename"
            val destFile = "$destDir\\$filename"
            val curlCmd = "New-Item -ItemType Directory -Force -Path '$destDir' | Out-Null; curl.exe -L -o '$destFile' '$url'"
            return "if (Get-Command hf -ErrorAction SilentlyContinue) { $hfCliCmd } else { Write-Host 'hf not found, downloading with curl...'; $curlCmd }"
        }

        /** Asset name pattern of the official llama.cpp Vulkan build for this machine. */
        fun llamaVulkanAssetPattern(isMac: Boolean, isArm: Boolean): String =
            when {
                isMac -> if (isArm) "bin-macos-arm64\\.tar\\.gz" else "bin-macos-x64\\.tar\\.gz"
                isArm -> "bin-ubuntu-vulkan-arm64\\.tar\\.gz"
                else -> "bin-ubuntu-vulkan-x64\\.tar\\.gz"
            }

        /**
         * PowerShell one-liner that installs the official llama.cpp Vulkan build
         * (Windows x64/arm64 zip) into the plugin-managed directory. Vulkan works
         * on every GPU vendor, NVIDIA RTX included.
         */
        fun windowsLlamaServerDownloadCommand(managedDir: String, isArm: Boolean): String {
            val pattern = if (isArm) "bin-win-vulkan-arm64\\.zip" else "bin-win-vulkan-x64\\.zip"
            return "New-Item -ItemType Directory -Force -Path '$managedDir' | Out-Null; " +
                "\$url = (Invoke-RestMethod 'https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=10').assets.browser_download_url " +
                "| Where-Object { \$_ -match '$pattern' } | Select-Object -First 1; " +
                "if (-not \$url) { Write-Host 'No llama.cpp Windows release asset found'; exit 1 }; " +
                "curl.exe -sL -o \"\$env:TEMP\\llama-cpp.zip\" \$url; " +
                "Expand-Archive -Path \"\$env:TEMP\\llama-cpp.zip\" -DestinationPath '$managedDir' -Force"
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val healthClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(HEALTH_CHECK_TIMEOUT_MS))
        .build()

    @Volatile
    private var lastKnownHealthy = false

    @Volatile
    private var lastHealthCheckAt = 0L

    @Volatile
    private var terminalStartInFlightUntil = 0L

    @Volatile
    private var firstStartNoticeShown = false

    init {
        scope.launch {
            while (isActive) {
                val wasHealthy = lastKnownHealthy
                val healthy = isServerHealthy()
                if (wasHealthy && !healthy) {
                    val settings = SweepSettings.getInstance()
                    val serverType = if (settings.serverType == "external") "External" else "Internal"
                    logger.warn("$serverType autocomplete server became unhealthy")
                    val message = if (settings.serverType == "external") {
                        "External autocomplete server is not reachable. Check your external server configuration."
                    } else {
                        "Internal autocomplete server stopped. Check the Vulcan Sweep Server terminal tab."
                    }
                    showNotification(message, NotificationType.WARNING)
                }
                delay(HEALTH_CHECK_INTERVAL_MS)
            }
        }
    }

    private fun getPort(): Int =
        try {
            SweepSettings.getInstance().autocompleteLocalPort
        } catch (_: Exception) {
            DEFAULT_PORT
        }

    fun getServerUrl(): String {
        val settings = SweepSettings.getInstance()
        return if (settings.serverType == "external") {
            "http://${settings.externalServerHost}:${settings.externalServerPort}"
        } else {
            "http://localhost:${getPort()}"
        }
    }

    fun isServerHealthy(timeoutMs: Long = HEALTH_CHECK_TIMEOUT_MS): Boolean {
        if (timeoutMs <= 0) return false
        val healthy = try {
            val request = HttpRequest.newBuilder()
                .uri(URI.create("${getServerUrl()}/health"))
                .timeout(Duration.ofMillis(minOf(HEALTH_CHECK_TIMEOUT_MS, timeoutMs)))
                .GET()
                .build()
            healthClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
        } catch (e: Exception) {
            false
        }
        lastKnownHealthy = healthy
        lastHealthCheckAt = System.currentTimeMillis()
        return healthy
    }

    /** Returns the polled health result when it is fresh enough for autocomplete. */
    fun recentServerHealth(maxAgeMs: Long = HEALTH_CHECK_INTERVAL_MS + HEALTH_CHECK_TIMEOUT_MS): Boolean? =
        lastKnownHealthy.takeIf { System.currentTimeMillis() - lastHealthCheckAt <= maxAgeMs }

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    fun restartServerInTerminal(project: Project) {
        // Send Ctrl+C first and let the poll coroutine run afterwards, so the stop
        // signal can never race against the newly started command.
        ApplicationManager.getApplication().invokeLater {
            try {
                val toolWindow = ToolWindowManager.getInstance(project)
                    .getToolWindow(TerminalToolWindowFactory.TOOL_WINDOW_ID)
                val content = toolWindow?.contentManager?.findContent(TERMINAL_TAB_NAME)
                val widget = content?.let { TerminalToolWindowManager.findWidgetByContent(it) }
                widget?.ttyConnector?.write("\u0003")
            } catch (e: Exception) {
                logger.warn("Failed to send Ctrl+C to terminal server tab: ${e.message}")
            }
        }
        scope.launch {
            repeat(10) {
                delay(500)
                if (!isServerHealthy()) {
                    startServerInTerminal(project)
                    return@launch
                }
            }
            logger.warn("Terminal autocomplete server did not stop after restart request")
        }
    }

    // --- llama-server support for native engine ---

    private fun getSelectedModel(): dev.sweep.assistant.autocomplete.edit.engine.NesModel {
        val modelId = SweepSettings.getInstance().autocompleteLocalModel
        return dev.sweep.assistant.autocomplete.edit.engine.NesModelConfig.getModel(modelId)
    }

    /**
     * Resolve llama-server binary on PATH.
     */
    private val isMac = System.getProperty("os.name").lowercase().contains("mac")

    @Volatile
    private var lastMissingLlamaNoticeAt = 0L

    /** Directory where the plugin installs the llama.cpp binaries it manages. */
    private fun llamaCppManagedDir(): File = File(System.getProperty("user.home"), ".cache/sweep/llama.cpp")

    private fun llamaServerExeName(): String = if (isWindows) "llama-server.exe" else "llama-server"

    private fun resolveLlamaServer(): String? {
        val exeName = llamaServerExeName()

        // Settings override wins
        runCatching { SweepSettings.getInstance().llamaServerPath.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                val f = File(it)
                if (f.isFile) return f.absolutePath
            }

        // Explicit env override
        System.getenv("LLAMA_SERVER_PATH")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val f = File(it)
            if (f.isFile) return f.absolutePath
        }

        // Plugin-managed install (~/.cache/sweep/llama.cpp), also found one level deep
        llamaCppManagedDir().takeIf { it.isDirectory }?.let { dir ->
            dir.walkTopDown().maxDepth(2)
                .firstOrNull { it.isFile && it.name == exeName }
                ?.let { return it.absolutePath }
        }

        val envPath = try {
            val env = com.intellij.util.EnvironmentUtil.getEnvironmentMap()
            if (env.isNotEmpty()) env["PATH"] else System.getenv("PATH")
        } catch (_: Throwable) {
            System.getenv("PATH")
        }

        if (!envPath.isNullOrEmpty()) {
            for (dir in envPath.split(File.pathSeparatorChar)) {
                if (dir.isEmpty()) continue
                val cand = File(dir, exeName)
                if (cand.isFile && cand.canExecute()) return cand.absolutePath
            }
        }

        // Check common locations
        val commonPaths = listOf(
            "/opt/homebrew/bin/llama-server",
            "/usr/local/bin/llama-server",
            System.getProperty("user.home") + "/.local/bin/llama-server",
        )
        for (path in commonPaths) {
            val f = File(path)
            if (f.isFile && f.canExecute()) return f.absolutePath
        }

        return null
    }

    /**
     * Resolve the GGUF model path.
     * Checks: 1) HuggingFace cache, 2) Sweep models cache (~/.cache/sweep/models/).
     * Returns the path to the .gguf file, or null if not cached yet.
     */
    private fun resolveModelPath(): String? {
        val model = getSelectedModel()

        // Check HuggingFace cache
        val hfCacheBase = File(System.getProperty("user.home"), ".cache/huggingface/hub")
        val modelDir = File(hfCacheBase, "models--${model.repo.replace("/", "--")}")
        if (modelDir.isDirectory) {
            val snapshotsDir = File(modelDir, "snapshots")
            if (snapshotsDir.isDirectory) {
                val snapshots = snapshotsDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
                for (snapshot in snapshots) {
                    val gguf = File(snapshot, model.filename)
                    if (gguf.isFile) return gguf.absolutePath
                }
            }
        }

        // Check Sweep models cache
        val sweepCache = File(System.getProperty("user.home"), ".cache/sweep/models/${model.filename}")
        if (sweepCache.isFile) return sweepCache.absolutePath

        return null
    }

    private val SWEEP_MODELS_DIR = System.getProperty("user.home") + "/.cache/sweep/models"

    /**
     * Build a shell command to download the model.
     * Tries hf first, falls back to curl.
     */
    private fun buildModelDownloadCommand(): String {
        val model = getSelectedModel()
        if (isWindows) return windowsModelDownloadCommand(model.repo, model.filename, SWEEP_MODELS_DIR)
        val hfCliCmd = "hf download ${model.repo} ${model.filename}"
        val url = "https://huggingface.co/${model.repo}/resolve/main/${model.filename}"
        val destDir = SWEEP_MODELS_DIR
        val destFile = "$destDir/${model.filename}"
        val curlCmd = "mkdir -p $destDir && curl -L -o \"$destFile\" \"$url\""

        // Shell one-liner: try hf, fall back to curl
        return "if command -v hf >/dev/null 2>&1; then $hfCliCmd; else echo 'hf not found, downloading with curl...' && $curlCmd; fi"
    }

    /**
     * Build the llama-server command with speculative decoding flags.
     */
    /**
     * Builds the llama-server command line. Flags are kept version-robust:
     * - `-ngl 999` offloads all layers (llama.cpp clamps to the layer count;
     *   `-ngl -1` is not understood by older builds).
     * - No `--flash-attn` value: older builds take a boolean flag, newer ones
     *   default to `auto` — omitting it is safe on both.
     * - n-gram speculative decoding flags depend on the build generation
     *   (probed once via --help):
     *     current builds   → `--spec-type ngram-mod` (defaults are 24/48/64)
     *     mid-2026 builds  → old tuning flag names (`--spec-ngram-size-n`, …)
     *     older builds     → not supported, plain flags only
     */
    private fun buildLlamaServerCommand(llamaServerPath: String, modelPath: String, port: Int): List<String> {
        val settings = runCatching { SweepSettings.getInstance() }.getOrNull()
        val flags = buildLlamaServerFlags(
            help = llamaHelpText(llamaServerPath),
            flashAttentionMode = settings?.flashAttentionMode ?: "on",
            contextSize = settings?.llamaContextSize ?: 0,
        )
        // Older builds without n-gram support get a one-time speed hint.
        if (!flags.contains("--spec-type")) {
            logger.info("llama-server without n-gram speculative decoding — using plain flags")
            notifyFasterBuildAvailable(llamaServerPath)
        }
        return mutableListOf(llamaServerPath, "-m", modelPath, "--port", port.toString()).also { it += flags }
    }

    @Volatile
    private var llamaHelpCache: Pair<String, String>? = null

    /** Probes `llama-server --help` once per binary path and caches the output. */
    private fun llamaHelpText(llamaServerPath: String): String {
        llamaHelpCache?.takeIf { it.first == llamaServerPath }?.let { return it.second }
        val help =
            runCatching {
                val process =
                    ProcessBuilder(llamaServerPath, "--help")
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().readText()
                process.waitFor()
                output
            }.getOrDefault("")
        llamaHelpCache = llamaServerPath to help
        return help
    }

    /**
     * Builds the full llama-server command for the visible terminal.
     */
    fun getServerCommand(project: Project? = null): String? {
        val llamaPath = resolveLlamaServer()
        if (llamaPath == null) {
            notifyLlamaServerMissing(project)
            return null
        }
        return buildServerCommand(llamaPath, getPort())
    }

    private fun buildServerCommand(
        llamaPath: String,
        port: Int,
    ): String {
        val extraArgs = runCatching { SweepSettings.getInstance().extraLlamaServerArgs.trim() }.getOrNull().orEmpty()
        fun render(args: List<String>): String =
            args.joinToString(" ") { if (it.contains(" ")) "\"$it\"" else it } +
                if (extraArgs.isEmpty()) "" else " $extraArgs"

        val modelPath = resolveModelPath()
        if (modelPath != null) {
            return render(buildLlamaServerCommand(llamaPath, modelPath, port))
        }

        // Model not downloaded yet — return a command that downloads first, then starts
        val model = getSelectedModel()
        val downloadCmd = buildModelDownloadCommand()
        val repoDirName = model.repo.replace("/", "--")
        val sweepCachePath = "$SWEEP_MODELS_DIR/${model.filename}"
        val serverCmd = render(buildLlamaServerCommand(llamaPath, "\$MODEL_PATH", port))

        return if (isWindows) {
            // The IDE terminal defaults to PowerShell (5.1 has no `&&` — join with `;`).
            val findModel = windowsModelResolutionCommand(repoDirName, model.filename, sweepCachePath)
            "$downloadCmd; if (\$LASTEXITCODE -ne 0) { Write-Host '[Vulcan Sweep] Model download failed.'; exit 1 }; " +
                "$findModel; $serverCmd"
        } else {
            val findModel = bashModelResolutionCommand(repoDirName, model.filename, sweepCachePath)
            "$downloadCmd && $findModel && $serverCmd"
        }
    }

    private fun addExitStatusNotice(command: String): String =
        // Exit codes 130 (SIGINT) and 143 (SIGTERM) are intentional stops (e.g. Ctrl+C
        // from the restart action), not crashes — don't report those.
        if (isWindows) {
            // The IDE terminal defaults to PowerShell on Windows.
            "$command; if (\$LASTEXITCODE -ne 0 -and \$LASTEXITCODE -ne 130 -and \$LASTEXITCODE -ne 143) " +
                "{ Write-Host \"[Vulcan Sweep] Server exited with code \$LASTEXITCODE. Check the terminal output.\" }"
        } else {
            "$command; exit_code=\$?; if [ \"\$exit_code\" -ne 0 ] && [ \"\$exit_code\" -ne 130 ] && [ \"\$exit_code\" -ne 143 ]; " +
                "then printf '\\n[Vulcan Sweep] Server exited with code %s. Check Vulkan/AMDGPU logs if this was a GPU crash.\\n' \"\$exit_code\"; fi"
        }

    /**
     * Notifies the user that llama-server is missing and offers a one-click
     * install of the official llama.cpp Vulkan build into the plugin-managed
     * directory, followed by an immediate server start.
     */
    private fun notifyLlamaServerMissing(project: Project?) {
        val now = System.currentTimeMillis()
        if (now - lastMissingLlamaNoticeAt < MISSING_LLAMA_NOTICE_COOLDOWN_MS) return
        lastMissingLlamaNoticeAt = now

        ApplicationManager.getApplication().invokeLater {
            try {
                val notification =
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup("Vulcan Sweep")
                        .createNotification(
                            "Vulcan Sweep",
                            "llama-server was not found. Install llama.cpp — use the command below " +
                                "(downloads the official Vulkan build into <code>~/.cache/sweep/llama.cpp</code>). " +
                                "Afterwards start the server from the Vulcan Sweep status bar menu.",
                            NotificationType.ERROR,
                        )
                notification.addAction(
                    NotificationAction.createSimpleExpiring("Copy brew command") {
                        CopyPasteManager
                            .getInstance()
                            .setContents(StringSelection("brew install llama.cpp"))
                    },
                )
                tarballDownloadCommand()?.let { cmd ->
                    notification.addAction(
                        NotificationAction.createSimpleExpiring("Copy download command") {
                            CopyPasteManager
                                .getInstance()
                                .setContents(StringSelection(cmd))
                        },
                    )
                }
                notification.notify(null)
            } catch (e: Exception) {
                logger.warn("Failed to show llama-server notification: ${e.message}")
            }
        }
    }

    /** One-time hint when the resolved llama-server lacks n-gram speculative decoding. */
    @Volatile
    private var speedHintShown = false

    private fun notifyFasterBuildAvailable(llamaServerPath: String) {
        if (speedHintShown) return
        speedHintShown = true

        ApplicationManager.getApplication().invokeLater {
            try {
                val notification =
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup("Vulcan Sweep")
                        .createNotification(
                            "Vulcan Sweep",
                            "llama-server at <code>$llamaServerPath</code> does not support n-gram " +
                                "speculative decoding, which speeds up suggestions by roughly a third on " +
                                "current builds. A newer llama.cpp build can be installed next to it " +
                                "(the plugin prefers <code>~/.cache/sweep/llama.cpp</code>).",
                            NotificationType.INFORMATION,
                        )
                if (!isMac) {
                    tarballDownloadCommand()?.let { cmd ->
                        notification.addAction(
                            NotificationAction.createSimpleExpiring("Copy faster build command") {
                                CopyPasteManager
                                    .getInstance()
                                    .setContents(StringSelection(cmd))
                            },
                        )
                    }
                }
                notification.notify(null)
            } catch (e: Exception) {
                logger.warn("Failed to show faster-build notification: ${e.message}")
            }
        }
    }

    /**
     * One-liner that installs the official llama.cpp Vulkan build into the
     * plugin-managed directory. Linux gets the distro-independent
     * <code>bin-ubuntu-vulkan-*</code> tarball, Windows the Vulkan zip via
     * PowerShell, macOS its own build. Returns null on unsupported platforms.
     */
    private fun tarballDownloadCommand(): String? {
        val dir = llamaCppManagedDir().absolutePath
        if (isWindows) {
            val isArm = System.getProperty("os.arch").lowercase().let { it.contains("aarch64") || it.contains("arm") }
            return windowsLlamaServerDownloadCommand(dir, isArm)
        }
        val pattern = llamaVulkanAssetPattern(isMac, System.getProperty("os.arch").lowercase().let { it.contains("aarch64") || it.contains("arm") })
        return "mkdir -p '$dir'\n" +
            "curl -sL \"\$(curl -s 'https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=10' " +
            "| grep -oE 'https://[^\"]+$pattern' | head -1)\" | tar -xz -C '$dir'\n"
    }

    /**
     * Shell command that installs the llama.cpp release build (llama-server) into
     * the plugin-managed directory. Returns null when the platform is not supported.
     */

    /**
     * Atomically claims the terminal-start cooldown window so that at most one
     * start command can be typed into the tab at a time (a second command would
     * land inside the running llama-server process). Claimed only when a start
     * is actually going to happen; released when no command can be built so a
     * failed resolution does not block the next user retry.
     */
    @Synchronized
    private fun beginTerminalStart(): Boolean {
        val now = System.currentTimeMillis()
        if (now < terminalStartInFlightUntil) return false
        terminalStartInFlightUntil = now + TERMINAL_START_COOLDOWN_MS
        return true
    }

    /**
     * Starts the local autocomplete server in a visible IDE terminal tab.
     * If the server is already healthy, does nothing.
     * Returns the outcome so callers can log why the server did or did not start.
     */
    fun startServerInTerminal(project: Project): TerminalStartResult {
        val settings = SweepSettings.getInstance()
        logger.info(
            "startServerInTerminal: serverType=${settings.serverType}, url=${getServerUrl()}, " +
                "inFlightCooldown=${System.currentTimeMillis() < terminalStartInFlightUntil}",
        )

        if (settings.serverType == "external") {
            logger.info("Skipping internal server start because external server is configured")
            return TerminalStartResult.EXTERNAL_SERVER
        }

        if (isServerHealthy()) {
            logger.info("Local autocomplete server is already running")
            return TerminalStartResult.ALREADY_HEALTHY
        }

        if (!beginTerminalStart()) {
            logger.info("Terminal server start already in flight; skipping duplicate start")
            return TerminalStartResult.START_IN_FLIGHT
        }

        val command = getServerCommand(project)?.let(::addExitStatusNotice)
        if (command == null) {
            // Nothing was started, so release the cooldown: the next retry must
            // not be blocked for a full cooldown window just because resolving
            // the command failed (e.g. llama-server or model not installed yet).
            terminalStartInFlightUntil = 0L
            logger.warn("llama-server command could not be resolved; no start attempted")
            return TerminalStartResult.COMMAND_UNRESOLVED
        }

        if (!firstStartNoticeShown) {
            firstStartNoticeShown = true
            showNotification(
                "Starting the local autocomplete server in the Terminal. The first start downloads llama-server (if missing) and the selected model.",
                NotificationType.INFORMATION,
            )
        }

        logger.info("Scheduled terminal start (cooldown ${TERMINAL_START_COOLDOWN_MS}ms): $command")

        ApplicationManager.getApplication().invokeLater {
            try {
                val toolWindow = ToolWindowManager.getInstance(project)
                    .getToolWindow(TerminalToolWindowFactory.TOOL_WINDOW_ID)
                if (toolWindow == null) {
                    logger.warn("Terminal tool window is not available; server start command was NOT sent")
                    showNotification(
                        "Failed to start the local autocomplete server: the Terminal tool window is not available.",
                        NotificationType.ERROR,
                    )
                    return@invokeLater
                }

                // Make the terminal visible so the user can watch the install/start output
                toolWindow.show()

                // Reuse existing terminal tab if one exists, otherwise create a new one
                val existingContent = toolWindow.contentManager.findContent(TERMINAL_TAB_NAME)
                val widget = existingContent?.let { TerminalToolWindowManager.findWidgetByContent(it) }

                if (widget == null) {
                    val workDir = project.basePath ?: System.getProperty("user.home")
                    logger.info("Creating terminal tab '$TERMINAL_TAB_NAME' in $workDir")
                    TerminalToolWindowManager
                        .getInstance(project)
                        .createShellWidget(workDir, TERMINAL_TAB_NAME, true, true)
                } else {
                    logger.info(
                        "Reusing existing terminal tab '$TERMINAL_TAB_NAME' (tty ready: ${widget.ttyConnector != null})",
                    )
                }

                // Wait for the terminal shell/TTY to finish initializing before sending the command.
                ApplicationManager.getApplication().executeOnPooledThread {
                    var attempts = 0
                    var widgetReady = false
                    while (attempts++ < 20) {
                        Thread.sleep(500)
                        val readyWidget = toolWindow.contentManager.findContent(TERMINAL_TAB_NAME)
                            ?.let { TerminalToolWindowManager.findWidgetByContent(it) }
                        if (readyWidget != null && (readyWidget is ShellTerminalWidget || readyWidget.ttyConnector != null)) {
                            widgetReady = true
                            val shellWidget = readyWidget as? ShellTerminalWidget
                            val viaExecuteCommand = shellWidget != null
                            ApplicationManager.getApplication().invokeLater {
                                try {
                                    if (viaExecuteCommand) {
                                        shellWidget?.executeCommand(command)
                                    } else {
                                        readyWidget.ttyConnector?.write(command + "\n")
                                    }
                                    logger.info(
                                        "Server start command sent to terminal via " +
                                            "${if (viaExecuteCommand) "executeCommand" else "ttyConnector"}",
                                    )
                                } catch (e: Throwable) {
                                    logger.warn("Failed to send command to terminal widget", e)
                                    showNotification(
                                        "Failed to send the server start command to the terminal: ${e.message}",
                                        NotificationType.ERROR,
                                    )
                                }
                            }
                            break
                        }
                        if (attempts % 4 == 0) {
                            logger.trace("Terminal TTY not ready yet (attempt $attempts of 20); waiting 500ms")
                        }
                    }
                    if (!widgetReady) {
                        logger.warn("Terminal TTY never became ready within 10s; the server start command was NOT sent")
                        showNotification(
                            "The Terminal tab did not become ready in time, so the local autocomplete server was not started. Check the Terminal tab and retry.",
                            NotificationType.ERROR,
                        )
                    }
                }
            } catch (e: Exception) {
                logger.warn("Failed to start local autocomplete server in terminal: ${e.message}")
                showNotification(
                    "Failed to open terminal for local autocomplete server: ${e.message}",
                    NotificationType.ERROR,
                )
            }
        }
        return TerminalStartResult.STARTED
    }

    private fun showNotification(
        content: String,
        type: NotificationType,
    ) {
        ApplicationManager.getApplication().invokeLater {
            try {
                val notificationGroup =
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup("Vulcan Sweep")

                notificationGroup?.createNotification("Vulcan Sweep", content, type)?.notify(null)
            } catch (e: Exception) {
                logger.warn("Failed to show notification: ${e.message}")
            }
        }
    }

    override fun dispose() {
        scope.cancel()
    }
}
