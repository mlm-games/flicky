package app.flicky.install

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import app.flicky.R
import app.flicky.data.local.AppDatabase
import app.flicky.data.local.AppVariant
import app.flicky.data.local.RepoConfig
import app.flicky.data.model.FDroidApp
import app.flicky.data.remote.HttpClientProvider
import app.flicky.data.remote.MirrorPolicyProvider
import app.flicky.data.remote.MirrorRegistry
import app.flicky.data.remote.ClientConfigurationException
import app.flicky.data.remote.parseProxyConfig
import app.flicky.data.remote.MirrorRegistry.Strategy
import app.flicky.data.repository.PreferredRepo
import app.flicky.data.repository.SettingsRepository
import app.flicky.data.repository.VariantSelector
import app.flicky.helper.AppVisibility
import app.flicky.helper.DebugLog
import app.flicky.notify.UpdateNotifications
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import rikka.shizuku.Shizuku
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import android.os.RemoteException
import java.io.*
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.resume

private data class InstallSessionResult(
    val success: Boolean,
    val wasCancelledByUser: Boolean = false,
    val deferred: Boolean = false
)

private data class CommittedSession(
    val sessionId: Int,
    val session: PackageInstaller.Session,
    val events: SharedFlow<InstallEvent>
)

class Installer(
    private val context: Context,
    private val settings: SettingsRepository,
    private val mirrorPolicies: MirrorPolicyProvider,
    private val httpClients: HttpClientProvider,
    private val db: AppDatabase
) {
    private val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager

    private val isDownloadManagerUsable: Boolean by lazy {
        try {
            dm != null &&
                context.packageManager.resolveContentProvider("downloads", 0) != null
        } catch (_: Exception) {
            false
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeDownloads = ConcurrentHashMap<String, Long>()
    private val cancelFlags = ConcurrentHashMap<String, Boolean>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val activeProcs = ConcurrentHashMap<String, Process>()
    private val downloadPermits = Semaphore(DOWNLOAD_PARALLELISM)
    private val commitMutex = Mutex()
    private val packageInstallLocks = ConcurrentHashMap<String, Mutex>()
    private val deferredSessions = ConcurrentHashMap<String, Int>()
    private val sessionsCleaned = AtomicBoolean(false)

    private val _tasks = MutableStateFlow<Map<String, TaskStage>>(emptyMap())
    val tasks: StateFlow<Map<String, TaskStage>> = _tasks.asStateFlow()

    private fun isCancelled(pkg: String) = cancelFlags[pkg] == true

    private fun emitStage(pkg: String, stage: TaskStage) {
        _tasks.update { it + (pkg to stage) }
    }

    companion object {
        private const val CACHE_DIR = "flicky_downloads"
        private const val CACHE_EXPIRY_HOURS = 1
        private const val CACHE_MAX_BYTES = 256L * 1024L * 1024L
        private const val STREAM_BUF = 64 * 1024
        const val DOWNLOAD_PARALLELISM = 3
        const val BATCH_WORKERS = DOWNLOAD_PARALLELISM + 1
        private const val DEFERRED_CONFIRM_TIMEOUT_MS = 30 * 60 * 1000L
    }

    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val errors: StateFlow<Map<String, String>> = _errors.asStateFlow()

    private fun setError(pkg: String, msg: String) {
        _errors.update { it + (pkg to msg) }
    }
    private fun clearError(pkg: String) {
        _errors.update { it - pkg }
    }

    init {
        pruneCache()
        scope.launch {
            if (sessionsCleaned.compareAndSet(false, true)) {
                val pi = context.packageManager.packageInstaller
                var cleaned = 0
                runCatching { pi.mySessions }.getOrDefault(emptyList()).forEach { info ->
                    if (runCatching { pi.abandonSession(info.sessionId) }.isSuccess) cleaned++
                }
                if (cleaned > 0) DebugLog.log("Installer", "Abandoned $cleaned stale sessions on startup")
            }
        }
    }

    fun open(packageName: String) {
        context.packageManager.getLaunchIntentForPackage(packageName)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); context.startActivity(it)
        }
    }

    fun uninstall(packageName: String) {
        val i = Intent(Intent.ACTION_DELETE, "package:$packageName".toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
    }

    fun cancel(packageName: String) {
        cancelFlags[packageName] = true
        activeDownloads.entries
            .filter { it.key.startsWith("$packageName-") }
            .toList()
            .forEach { (key, id) ->
                runCatching { dm?.remove(id) }
                activeDownloads.remove(key)
            }
        activeCalls.remove(packageName)?.cancel()
        activeProcs.remove(packageName)?.let { process ->
            runCatching { process.destroyForciblyCompat() }
        }
        scope.launch(Dispatchers.IO) {
            getBaseCacheDir().listFiles()?.forEach { f ->
                if (f.name.startsWith("$packageName-")) {
                    runCatching { f.delete() }
                }
            }
        }
        emitStage(packageName, TaskStage.Cancelled)
        deferredSessions.remove(packageName)?.let { sessionId ->
            SessionInstallBus.publish(sessionId, PackageInstaller.STATUS_FAILURE_ABORTED)
        }
    }

    private fun clearCancel(packageName: String) { cancelFlags.remove(packageName) }

    fun clearDownloadCache() {
        getBaseCacheDir().listFiles()?.forEach { f -> runCatching { f.delete() } }
    }

    suspend fun install(app: FDroidApp): Boolean {
        return try {
            val settingsState = settings.settingsFlow.first()
            val pref = PreferredRepo.fromIndex(settingsState.preferredRepo)
            val ignoreUnstable = settingsState.ignoreUnstable
            val variants = runCatching { db.appDao().variantsFor(app.packageName) }.getOrElse { emptyList() }
            val chosen = VariantSelector.pick(variants, pref, ignoreUnstable = ignoreUnstable)
            val req = when {
                chosen != null -> resolve(chosen)
                else -> resolve(app)
            } ?: return false
            installSerialized(req)
        } catch (t: Throwable) {
            Log.e("Installer", "Top-level install failed for ${app.packageName}", t)
            emitStage(app.packageName, TaskStage.Finished(false))
            false
        }
    }

    suspend fun install(variant: AppVariant): Boolean {
        return try {
            val req = resolve(variant) ?: return false
            installSerialized(req)
        } catch (t: Throwable) {
            Log.e("Installer", "Top-level variant install failed for ${variant.packageName}", t)
            emitStage(variant.packageName, TaskStage.Finished(false))
            false
        }
    }

    private suspend fun logStream(tag: String, pkg: String, stream: InputStream) = withContext(Dispatchers.IO) {
        BufferedReader(InputStreamReader(stream)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                DebugLog.log(tag, line)
                val l = line.trim()
                if (l.startsWith("Failure", ignoreCase = true) || l.contains("INSTALL_FAILED_", ignoreCase = true)) {
                    val token = l.substringAfter('[').substringBefore(']').ifBlank { l }
                    setError(pkg, friendlyPmFailureFromToken(token, l))
                }
                line = reader.readLine()
            }
        }
    }

    private suspend fun executeWithProcess(
        packageName: String,
        processBuilder: () -> Process?,
        pipeData: suspend (Process) -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        var process: Process? = null
        var stdoutJob: Job? = null
        var stderrJob: Job? = null

        try {
            process = processBuilder()
            if (process == null) {
                DebugLog.log("Installer", "Process creation failed for $packageName")
                return@withContext false
            }

            activeProcs[packageName] = process

            stdoutJob = launch { logStream("su-stdout", packageName, process.inputStream) }
            stderrJob = launch { logStream("su-stderr", packageName, process.errorStream) }

            val pipeOk = pipeData(process)
            if (!pipeOk) {
                DebugLog.log("Installer", "Pipe data failed for $packageName")
                // Don't return early, wait for error logs
            }

            val exitCode = process.waitFor()
            DebugLog.log("Installer", "Process for $packageName finished with exit code: $exitCode")

            stdoutJob.join()
            stderrJob.join()

            return@withContext exitCode == 0
        } catch (e: Exception) {
            DebugLog.log("Installer", "Process execution failed for $packageName: ${e.message}")
            false
        } finally {
            withContext(NonCancellable) {
                stdoutJob?.cancel()
                stderrJob?.cancel()
                activeProcs.remove(packageName)
                process?.destroyForciblyCompat()
            }
        }
    }

    private suspend fun installSerialized(req: ResolvedApk): Boolean =
        packageInstallLocks.computeIfAbsent(req.packageName) { Mutex() }.withLock {
            installResolved(req)
        }

    private suspend fun installResolved(req: ResolvedApk): Boolean = withContext(NonCancellable) {
        val settingsState = settings.settingsFlow.first()
        val primaryMode = settingsState.installerMode
        val fallbackRaw = settingsState.fallbackInstallerMode
        val fallbackMode = if (fallbackRaw <= 0) -1 else fallbackRaw - 1
        val showDebug = settingsState.showDebugInfo

        val existedBefore = cacheFileFor(req).exists()
        if (showDebug) DebugLog.log("Installer", "Starting ${req.packageName} via primary mode=$primaryMode" +
                (if (fallbackMode >= 0) ", fallback=$fallbackMode" else ""))

        emitStage(req.packageName, TaskStage.Downloading(0f))
        val file = downloadPermits.withPermit { prepare(req, showDebug) } ?: return@withContext false

        val modesToTry = buildList {
            add(primaryMode)
            if (fallbackMode >= 0 && fallbackMode != primaryMode) add(fallbackMode)
        }

        val result = attemptModes(modesToTry, file, req.packageName, req.sha256)

        if (isCancelled(req.packageName)) {
            emitStage(req.packageName, TaskStage.Cancelled)
        } else if (result.wasCancelledByUser) {
            emitStage(req.packageName, TaskStage.Cancelled)
        } else if (result.deferred) {
            // The deferred-confirmation collector advances it once the user acts on the notification or in-app button.
        } else {
            emitStage(req.packageName, TaskStage.Finished(result.success))
        }

        if (showDebug) DebugLog.log("Installer", "Install ${if (result.success) "succeeded" else "failed"} for ${req.packageName} (cancelled=${result.wasCancelledByUser})")

        if (!settings.settingsFlow.first().keepCache && !existedBefore) {
            scheduleCleanup(file)
        }
        clearCancel(req.packageName)
        return@withContext result.success && !result.wasCancelledByUser
    }

    private suspend fun prepare(req: ResolvedApk, showDebug: Boolean): File? {
        if (!hasSpaceForDownload(req.size)) {
            val needed = requiredCacheBytes(req.size)
            val msg = context.getString(R.string.error_not_enough_storage, formatMegabytes(needed))
            DebugLog.log("Installer", "Not enough storage for ${req.packageName}: need $needed bytes")
            setError(req.packageName, msg)
            emitStage(req.packageName, TaskStage.Finished(false))
            clearCancel(req.packageName)
            return null
        }

        val file = download(req) ?: run {
            if (isCancelled(req.packageName))
                emitStage(req.packageName, TaskStage.Cancelled)
            else
                emitStage(req.packageName, TaskStage.Finished(false))
            if (showDebug) DebugLog.log("Installer", "Download failed for ${req.packageName}")
            clearCancel(req.packageName)
            return null
        }

        emitStage(req.packageName, TaskStage.Verifying)
        if (isCancelled(req.packageName)) {
            emitStage(req.packageName, TaskStage.Cancelled); clearCancel(req.packageName)
            return null
        }
        if (req.sha256.isNotBlank() && !verifySha256File(file, req.sha256)) {
            if (showDebug) DebugLog.log("Installer", "SHA256 mismatch for ${req.packageName}")
            file.delete()
            emitStage(req.packageName, TaskStage.Finished(false))
            clearCancel(req.packageName)
            return null
        }

        val pm = context.packageManager
        val installed = Signatures.installedCertDigests(pm, req.packageName)
        val incoming = Signatures.archiveCertDigests(pm, file)

        if (!Signatures.isReplaceAllowed(installed, incoming)) {
            val msg = "Update blocked: the installed app is signed with a different key. " +
                    "Android doesn’t allow updating across different signatures. " +
                    "Uninstall the current app first to install this build (this will delete its data)."
            DebugLog.log("Installer", "Signature mismatch for ${req.packageName}")
            setError(req.packageName, msg)
            emitStage(req.packageName, TaskStage.Finished(false))
            clearCancel(req.packageName)
            return null
        }
        clearError(req.packageName)
        return file
    }

    private suspend fun attemptModes(
        modesToTry: List<Int>,
        file: File,
        packageName: String,
        sha256: String
    ): InstallSessionResult {
        var result = InstallSessionResult(success = false)
        for ((attempt, mode) in modesToTry.withIndex()) {
            if (isCancelled(packageName)) break

            if (attempt > 0) {
                clearError(packageName)
                val modeName = when (mode) {
                    0 -> "System"
                    1 -> "Session"
                    2 -> "Root"
                    3 -> "Shizuku"
                    4 -> "App Manager"
                    5 -> "Dhizuku"
                    else -> "System"
                }
                DebugLog.log("Installer", "Primary failed; trying fallback mode=$mode ($modeName) for $packageName")
                Toast.makeText(context, "Primary installer failed; trying $modeName", Toast.LENGTH_SHORT).show()
                setError(packageName, "Primary installer failed; trying fallback method")
            }

            result = tryInstallWithMode(mode, file, packageName, sha256)

            if (result.success || result.wasCancelledByUser || result.deferred || isCancelled(packageName)) {
                if (result.success) clearError(packageName)
                break
            }
        }
        return result
    }

    private suspend fun tryInstallWithMode(
        mode: Int,
        file: File,
        packageName: String,
        sha256: String
    ): InstallSessionResult {
        return when (mode) {
            0 -> InstallSessionResult(installSystem(file, packageName))
            1 -> installViaSession(file, packageName, sha256)
            2 -> InstallSessionResult(installRootStream(file, packageName))
            3 -> InstallSessionResult(installShizukuStream(file, packageName))
            4 -> InstallSessionResult(installAppManager(file, packageName))
            5 -> installViaDhizukuSession(file, packageName, sha256)
            else -> InstallSessionResult(installSystem(file, packageName))
        }
    }

    private val sessionCommitSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    private suspend fun installViaSession(
        file: File,
        packageName: String,
        sha256: String
    ): InstallSessionResult {
        if (!sessionCommitSupported) {
            DebugLog.log("Installer", "Session commit unsupported below API 26; using system installer")
            return InstallSessionResult(installSystem(file, packageName))
        }
        return installSessionFromFile(file, packageName, sha256)
    }

    private suspend fun installViaDhizukuSession(
        file: File,
        packageName: String,
        sha256: String
    ): InstallSessionResult {
        if (!sessionCommitSupported) {
            DebugLog.log("Installer", "Dhizuku session unsupported below API 26; using system installer")
            return InstallSessionResult(installSystem(file, packageName))
        }
        return installDhizukuSessionFromFile(file, packageName, sha256)
    }

    private data class ResolvedApk(
        val packageName: String,
        val title: String,
        val urls: List<String>,
        val sha256: String,
        val size: Long,
        val repoBase: String,
        val trustMode: String,
        val hasBasicAuth: Boolean = false,
        val configBase: String = ""
    )

    private fun normalize(urlOrId: String) = urlOrId.trim().trimEnd('/')

    private suspend fun repoConfigFor(baseUrl: String): RepoConfig? =
        runCatching { db.repoConfigDao().get(baseUrl) }.getOrNull()

    private suspend fun resolve(app: FDroidApp): ResolvedApk? {
        val title = "${app.name} ${app.version}"
        val base = resolveBase(app.repositoryUrl.ifBlank { app.repository })
        val (dlBase, trustMode) = resolveDownloadBaseAndTrust(base)
        val urls = resolveUrls(dlBase, app.apkUrl)
        val cfg = repoConfigFor(base)
        val hasBasicAuth = cfg?.basicAuthUser?.isNotBlank() == true
        return ResolvedApk(
            app.packageName, title, urls, app.sha256, app.size, dlBase, trustMode, hasBasicAuth, base
        )
    }

    private suspend fun resolve(variant: AppVariant): ResolvedApk? {
        val title = "${variant.packageName} ${variant.versionName}"
        val base = resolveBase(variant.repositoryUrl)
        val (dlBase, trustMode) = resolveDownloadBaseAndTrust(base)
        val urls = resolveUrls(dlBase, variant.apkUrl)
        val cfg = repoConfigFor(base)
        val hasBasicAuth = cfg?.basicAuthUser?.isNotBlank() == true
        return ResolvedApk(
            variant.packageName, title, urls, variant.sha256, variant.size, dlBase, trustMode, hasBasicAuth, base
        )
    }

    private suspend fun resolveDownloadBaseAndTrust(baseUrl: String): Pair<String, String> {
        val cfg: RepoConfig? = repoConfigFor(baseUrl)
        val dlBase = normalize(cfg?.downloadBase?.takeIf { it.isNotBlank() } ?: baseUrl)
        val trust = cfg?.trustMode ?: "HttpsOnly"
        return dlBase to trust
    }

    private fun clientBaseFor(req: ResolvedApk): String =
        if (req.hasBasicAuth && req.configBase.isNotBlank()) req.configBase else req.repoBase

    private suspend fun resolveUrls(repoBase: String, apkPathOrUrl: String): List<String> {
        if (apkPathOrUrl.startsWith("http://") || apkPathOrUrl.startsWith("https://")) {
            val abs = normalize(apkPathOrUrl)
            val policy = mirrorPolicies.policyFor(repoBase)
            val basesRaw = MirrorRegistry.candidates(
                base = repoBase,
                includeOnion = policy.includeOnion,
                strategy = if (policy.rotateMirrors) policy.strategy else Strategy.StickyLastGood
            )
            val (dlBase, trustMode) = resolveDownloadBaseAndTrust(repoBase)
            val allBasesToMatch = (listOf(normalize(dlBase)) + basesRaw).distinct()
            val matchedBase = allBasesToMatch.firstOrNull { base ->
                val prefix = if (abs.startsWith("$base/")) "$base/" else base
                abs.startsWith(prefix)
            }
            if (matchedBase != null) {
                val prefix = if (abs.startsWith("$matchedBase/")) "$matchedBase/" else matchedBase
                val relPath = abs.removePrefix(prefix).trimStart('/')
                val filteredBases = when {
                    trustMode.equals("HttpsOnly", true) ||
                            trustMode.equals("Pinned", true) ||
                            trustMode.equals("CustomCA", true) ||
                            trustMode.equals("SystemPlusCustomCA", true) -> (listOf(normalize(dlBase)) + basesRaw)
                        .distinct()
                        .filter { it.startsWith("https://") || (policy.includeOnion && it.contains(".onion")) }
                    else -> (listOf(normalize(dlBase)) + basesRaw).distinct()
                }
                return filteredBases.map { b -> "${normalize(b)}/$relPath" }
            }
            return listOf(abs)
        }
        val policy = mirrorPolicies.policyFor(repoBase)
        val basesRaw = MirrorRegistry.candidates(
            base = repoBase,
            includeOnion = policy.includeOnion,
            strategy = if (policy.rotateMirrors) policy.strategy else Strategy.StickyLastGood
        )
        val (dlBase, trustMode) = resolveDownloadBaseAndTrust(repoBase)
        val filteredBases = when {
            trustMode.equals("HttpsOnly", true) ||
                    trustMode.equals("Pinned", true) ||
                    trustMode.equals("CustomCA", true) ||
                    trustMode.equals("SystemPlusCustomCA", true) -> (listOf(normalize(dlBase)) + basesRaw)
                .distinct()
                .filter { it.startsWith("https://") || (policy.includeOnion && it.contains(".onion")) }
            else -> (listOf(normalize(dlBase)) + basesRaw).distinct()
        }
        val path = apkPathOrUrl.trimStart('/')
        return filteredBases.map { b -> "${normalize(b)}/$path" }
    }

    private suspend fun resolveBase(repo: String): String {
        if (repo.startsWith("http")) return normalize(repo)
        val repos = runCatching { settings.repositoriesFlow.first() }.getOrElse { emptyList() }
        val norm = normalize(repo)
        val byName = repos.firstOrNull { it.name.equals(norm, true) }
        val byUrl = repos.firstOrNull { normalize(it.url).equals(norm, true) }
        return normalize(byName?.url ?: byUrl?.url ?: "https://f-droid.org/repo")
    }

    private fun getBaseCacheDir(): File {
        val base = context.externalCacheDir ?: context.cacheDir
        return File(base, CACHE_DIR).apply { mkdirs() }
    }

    private fun requiredCacheBytes(size: Long): Long = size + size / 10 + 16L * 1024 * 1024

    private fun hasSpaceForDownload(size: Long): Boolean {
        if (size <= 0) return true
        val available = runCatching {
            StatFs(getBaseCacheDir().absolutePath).availableBytes
        }.getOrDefault(Long.MAX_VALUE)
        return available >= requiredCacheBytes(size)
    }

    private fun formatMegabytes(bytes: Long): String {
        val mb = bytes / (1024L * 1024L)
        return if (mb >= 1024) "%.1f GB".format(Locale.US, mb / 1024f)
        else "${mb.coerceAtLeast(1)} MB"
    }

    private fun cacheFileFor(req: ResolvedApk): File {
        val key = if (req.sha256.isNotBlank()) req.sha256.take(12) else req.size.toString()
        return File(getBaseCacheDir(), "${req.packageName}-$key.apk")
    }

    private suspend fun preflightPickUrl(repoBase: String, urls: List<String>): String? {
        val client = runCatching { httpClients.clientFor(repoBase) }.getOrNull() ?: return urls.firstOrNull()
        for (u in urls) {
            runCatching {
                val req = Request.Builder().url(u).header("Range", "bytes=0-0").get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful || resp.code in 200..399) return u
                }
            }.onFailure {
                if (it is SSLHandshakeException) {
                    DebugLog.log("Downloader", "TLS handshake failed for $u (${it.message})")
                }
            }
        }
        return null
    }

    private fun defaultStreamingClient(): OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(true)
        .build()

    private suspend fun download(req: ResolvedApk): File? = withContext(Dispatchers.IO) {
        val out = cacheFileFor(req)
        if (out.exists()) return@withContext out
        if (isCancelled(req.packageName)) return@withContext null

        val appSettings = settings.settingsFlow.first()
        val failOnTrustErrors = appSettings.failOnTrustErrors
        val proxyConfig = parseProxyConfig(appSettings)
        val proxyEnabled = proxyConfig != null

        val preferred = preflightPickUrl(clientBaseFor(req), req.urls)
        val tryUrls = if (preferred != null) listOf(preferred) + req.urls.filterNot { it == preferred } else req.urls
        val userAgent = "Flicky/${app.flicky.BuildConfig.VERSION_NAME} (${Build.MODEL}; ${Build.SUPPORTED_ABIS.joinToString()})"

        val mustUseProviderClient = proxyEnabled ||
                req.hasBasicAuth ||
                req.trustMode.equals("Pinned", true) ||
                req.trustMode.equals("CustomCA", true) ||
                req.trustMode.equals("SystemPlusCustomCA", true) ||
                req.trustMode.equals("InsecureHttp", true)

        if (req.hasBasicAuth) {
            DebugLog.log("Downloader", "Basic auth repo: streaming (DownloadManager cannot send credentials)")
        }

        for (url in tryUrls) {
            if (mustUseProviderClient) {
                val client = try { httpClients.clientFor(clientBaseFor(req)) } catch (e: ClientConfigurationException) {
                    DebugLog.log("Downloader", "TLS policy failed: ${e.message}")
                    throw e
                } catch (e: Exception) {
                    DebugLog.log("Downloader", "TLS client failed: ${e.message}")
                    if (proxyEnabled || failOnTrustErrors) throw e
                    defaultStreamingClient()
                }
                DebugLog.log("Downloader", "Pinned/CustomCA/SystemPlusCustomCA: streaming for $url (strict=$failOnTrustErrors)")
                val ok = streamWithOkHttp(
                    client = client, url = url, dest = out, userAgent = userAgent, referer = req.repoBase,
                    expectedSize = req.size, packageName = req.packageName,
                )
                if (ok && out.exists()) {
                    MirrorRegistry.markHealthy(req.repoBase, url)
                    return@withContext out
                } else {
                    runCatching { if (out.exists()) out.delete() }
                    continue
                }
            }

            if (isDownloadManagerUsable && dm != null) {
                try {
                    val request = DownloadManager.Request(url.toUri())
                        .setTitle(req.title)
                        .setDescription(context.getString(R.string.settings_downloads))
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setAllowedOverMetered(true)
                        .setAllowedOverRoaming(true)
                        .apply {
                            addRequestHeader("User-Agent", userAgent)
                            addRequestHeader("Accept-Encoding", "gzip, deflate")
                            addRequestHeader("Referer", req.repoBase)
                            context.externalCacheDir?.let { setDestinationUri(Uri.fromFile(out)) }
                        }

                    DebugLog.log("Downloader", "Enqueue (DM) $url")
                    val id = dm.enqueue(request)
                    activeDownloads[out.name] = id
                    val uri = monitorDownload(id, req.packageName, url)
                    activeDownloads.remove(out.name)

                    if (uri != null) {
                        if (!out.exists()) {
                            runCatching {
                                context.contentResolver.openInputStream(uri)?.use { src ->
                                    out.outputStream().use { dst -> src.copyTo(dst) }
                                }
                            }
                        }
                        if (out.exists()) {
                            MirrorRegistry.markHealthy(req.repoBase, url)
                            return@withContext out
                        }
                    } else {
                        runCatching { if (out.exists()) out.delete() }
                    }
                } catch (e: Exception) {
                    DebugLog.log("Downloader", "DownloadManager failed for $url: ${e.message}; falling back to streaming")
                    runCatching { if (out.exists()) out.delete() }
                }
            } else {
                DebugLog.log("Downloader", "DownloadManager unavailable; using streaming for $url")
            }

            DebugLog.log("Downloader", "Fallback to streaming for $url")
            val client = try { httpClients.clientFor(clientBaseFor(req)) } catch (e: ClientConfigurationException) {
                DebugLog.log("Downloader", "TLS policy failed: ${e.message}")
                throw e
            } catch (e: Exception) {
                if (proxyEnabled || failOnTrustErrors) {
                    DebugLog.log("Downloader", "TLS client failed (strict): ${e.message}")
                    throw e
                } else defaultStreamingClient()
            }
            val ok = streamWithOkHttp(
                client = client, url = url, dest = out, userAgent = userAgent, referer = req.repoBase,
                expectedSize = req.size, packageName = req.packageName,
            )
            if (ok && out.exists()) {
                MirrorRegistry.markHealthy(req.repoBase, url)
                return@withContext out
            } else {
                runCatching { if (out.exists()) out.delete() }
            }
        }
        null
    }

    private fun streamWithOkHttp(
        client: OkHttpClient, url: String, dest: File, userAgent: String, referer: String,
        expectedSize: Long, packageName: String,
    ): Boolean {
        return try {
            val already = if (dest.exists()) dest.length().coerceAtLeast(0L) else 0L
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .header("Accept-Encoding", "gzip, deflate")
                .header("Referer", referer)
            if (already > 0) reqBuilder.header("Range", "bytes=$already-")

            val call = client.newCall(reqBuilder.build())
            activeCalls[packageName] = call
            call.execute().use { resp ->
                activeCalls.remove(packageName)
                val isResume = already > 0
                val isPartial = resp.code == 206
                if (isResume && !isPartial) {
                    if (dest.exists()) dest.delete()
                }
                if (!(resp.isSuccessful || isPartial)) {
                    DebugLog.log("Downloader", "HTTP ${resp.code} for $url")
                    return false
                }
                val body = resp.body
                val totalFromServer = body.contentLength().takeIf { it > 0 } ?: -1L
                val totalTarget = if (totalFromServer > 0 && isPartial) already + totalFromServer else (if (totalFromServer > 0) totalFromServer else expectedSize)

                dest.parentFile?.mkdirs()
                val append = isResume && isPartial
                FileOutputStream(dest, append).use { os ->
                    body.byteStream().use { ins ->
                        val buf = ByteArray(STREAM_BUF)
                        var written = if (append) already else 0L
                        var r = ins.read(buf)
                        var last = System.nanoTime()
                        while (r != -1) {
                            if (isCancelled(packageName)) { return false }
                            os.write(buf, 0, r); written += r
                            val now = System.nanoTime()
                            if (totalTarget > 0 && now - last > 30_000_000L) {
                                val p = (written.toDouble() / totalTarget.toDouble()).toFloat().coerceIn(0f, 0.999f)
                                emitStage(packageName, TaskStage.Downloading(p))
                                last = now
                            }
                            r = ins.read(buf)
                        }
                        os.flush()
                    }
                }
                emitStage(packageName, TaskStage.Downloading(1f))
                true
            }
        } catch (t: Throwable) {
            DebugLog.log("Downloader", "Direct stream error for $url: ${t.message}")
            false
        }
    }

    private suspend fun monitorDownload(id: Long, packageName: String, url: String): Uri? = withContext(Dispatchers.IO) {
        val downloadManager = dm ?: return@withContext null
        val q = DownloadManager.Query().setFilterById(id)
        var lastProgress = -1f
        var lastStatusChange = System.currentTimeMillis()
        var lastStatus = -1
        fun reasonText(code: Int): String = when (code) {
            DownloadManager.ERROR_CANNOT_RESUME -> "Cannot resume"
            DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Device not found"
            DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "File exists"
            DownloadManager.ERROR_FILE_ERROR -> "File error"
            DownloadManager.ERROR_HTTP_DATA_ERROR -> "HTTP data error"
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "No space"
            DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Too many redirects"
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "HTTP code"
            DownloadManager.ERROR_UNKNOWN -> "Unknown"
            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Waiting for Wi‑Fi"
            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Waiting for network"
            DownloadManager.PAUSED_WAITING_TO_RETRY -> "Retrying"
            else -> "Pending"
        }
        while (isActive) {
            if (isCancelled(packageName)) { runCatching { downloadManager.remove(id) }; return@withContext null }
            val c = downloadManager.query(q)
            c.use { c ->
                if (c != null && c.moveToFirst()) {
                    val statusIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    val status = if (statusIdx != -1) c.getInt(statusIdx) else DownloadManager.STATUS_PENDING
                    val reasonIdx = c.getColumnIndex(DownloadManager.COLUMN_REASON)
                    val reason = if (reasonIdx != -1 && !c.isNull(reasonIdx)) c.getInt(reasonIdx) else 0

                    if (status != lastStatus) {
                        lastStatus = status
                        lastStatusChange = System.currentTimeMillis()
                        DebugLog.log("Downloader", "Status=$status (${reasonText(reason)}) for $url")
                    }

                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            emitStage(packageName, TaskStage.Downloading(1f))
                            return@withContext downloadManager.getUriForDownloadedFile(id)
                        }

                        DownloadManager.STATUS_FAILED -> {
                            DebugLog.log("Downloader", "Failed (${reasonText(reason)}) for $url")
                            return@withContext null
                        }

                        DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED, DownloadManager.STATUS_PENDING -> {
                            val soFarIdx = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                            val totalIdx = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                            if (soFarIdx != -1 && totalIdx != -1) {
                                val total = c.getLong(totalIdx)
                                if (total > 0) {
                                    val p = c.getLong(soFarIdx).toFloat() / total.toFloat()
                                    if (p != lastProgress) {
                                        if (isCancelled(packageName)) { runCatching { downloadManager.remove(id) }; return@withContext null }
                                        lastProgress = p
                                        emitStage(packageName, TaskStage.Downloading(p.coerceIn(0f, 0.999f)))
                                    }
                                }
                            }
                            val waitingOnNetwork = reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK ||
                                    reason == DownloadManager.PAUSED_QUEUED_FOR_WIFI
                            val elapsed = System.currentTimeMillis() - lastStatusChange
                            if (!waitingOnNetwork && (status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED)) {
                                if (elapsed > 30_000) {
                                    DebugLog.log("Downloader", "Stalled ($elapsed ms) on $url, switching")
                                    runCatching { downloadManager.remove(id) }
                                    return@withContext null
                                }
                            }
                        }
                    }
                }
            }
            delay(300)
        }
        null
    }

    private fun verifySha256File(file: File, expectedHex: String): Boolean = try {
        FileInputStream(file).use { fis ->
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(8192)
            var r = fis.read(buf)
            while (r != -1) { md.update(buf, 0, r); r = fis.read(buf) }
            md.digest().joinToString("") { "%02x".format(it) }.equals(expectedHex, true)
        }
    } catch (_: Exception) { false }

    private suspend fun installSystem(file: File, packageName: String): Boolean {
        if (!AppVisibility.isForeground) {
            DebugLog.log("Installer", "Skipping system installer in background for $packageName")
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = "package:${context.packageName}".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i); return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val launched = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }); true
        }.getOrDefault(false)
        if (!launched) return false

        return awaitPackageInstall(packageName)
    }

    private suspend fun installAppManager(file: File, packageName: String): Boolean {
        if (!AppVisibility.isForeground) {
            DebugLog.log("Installer", "Skipping App Manager installer in background for $packageName")
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

            val amIntent = Intent("io.github.muntashirakon.AppManager.action.INSTALL").apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("io.github.muntashirakon.AppManager.extra.CLOSE_ON_COMPLETE", true)
            }

            if (context.packageManager.resolveActivity(amIntent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                context.startActivity(amIntent)
            } else {
                // Fallback to standard VIEW intent targeting App Manager
                val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    setPackage("io.github.muntashirakon.AppManager")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }

                if (context.packageManager.resolveActivity(fallbackIntent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
                    setError(packageName, "App Manager is not installed")
                    return false
                }
                context.startActivity(fallbackIntent)
            }

            awaitPackageInstall(packageName)
        } catch (e: Exception) {
            DebugLog.log("Installer", "App Manager install failed: ${e.message}")
            false
        }
    }

    private suspend fun awaitPackageInstall(
        packageName: String,
        timeoutMs: Long = 300_000L // 5 minutes max
    ): Boolean {
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        val pkg = intent?.data?.schemeSpecificPart
                        if (pkg == packageName) {
                            try { context.unregisterReceiver(this) } catch (_: Exception) {}
                            cont.resume(true)
                        }
                    }
                }
                context.registerReceiver(receiver, filter)
                cont.invokeOnCancellation {
                    try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
                }
            }
        }
        return result == true
    }

    @SuppressLint("RequestInstallPackagesPolicy")
    private suspend fun installSessionFromFileInternal(
        file: File,
        packageName: String,
        expectedSha256: String = "",
        tweakParams: (PackageInstaller.SessionParams) -> Unit = {}
    ): InstallSessionResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = "package:${context.packageName}".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(i); return InstallSessionResult(false)
        }
        if (expectedSha256.isNotBlank() && !verifySha256File(file, expectedSha256)) return InstallSessionResult(false)

        val pm = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            .apply {
                setAppPackageName(packageName)
                setSize(file.length().coerceAtLeast(1L))
                setInstallLocation(PackageInfo.INSTALL_LOCATION_AUTO)
                if (Build.VERSION.SDK_INT >= 26) {
                    setInstallReason(PackageManager.INSTALL_REASON_USER)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    setRequestUpdateOwnership(true)
                }
            }

        tweakParams(params)

        val committed = commitMutex.withLock {
            val sessionId = try {
                pm.createSession(params)
            } catch (e: IllegalStateException) {
                DebugLog.log("Installer", "createSession failed (${e.message}), cleaning stale sessions and retrying once")
                var cleaned = 0
                val inFlight = SessionInstallBus.activeSessionIds()
                runCatching { pm.mySessions }.getOrDefault(emptyList()).forEach { info ->
                    if (info.sessionId !in inFlight && runCatching { pm.abandonSession(info.sessionId) }.isSuccess) cleaned++
                }
                try {
                    pm.createSession(params)
                } catch (e2: IllegalStateException) {
                    DebugLog.log("Installer", "createSession still failing after cleaning $cleaned sessions")
                    setError(packageName, "Too many pending installs. Restart Flicky and try again.")
                    return@withLock null
                }
            }
            val session = pm.openSession(sessionId)
            val total = file.length().coerceAtLeast(1L)
            val writeOk = withContext(Dispatchers.IO) {
                FileInputStream(file).use { fis ->
                    session.openWrite("base.apk", 0, -1).use { out ->
                        val buf = ByteArray(STREAM_BUF)
                        var written = 0L
                        var r = fis.read(buf)
                        while (r != -1) {
                            if (isCancelled(packageName)) {
                                runCatching { out.flush() }
                                return@withContext false
                            }
                            out.write(buf, 0, r)
                            written += r
                            emitStage(
                                packageName,
                                TaskStage.Installing(
                                    (written.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                )
                            )
                            r = fis.read(buf)
                        }
                        session.fsync(out)
                    }
                }
                true
            }
            if (!writeOk || isCancelled(packageName)) {
                runCatching { session.abandon() }
                emitStage(packageName, TaskStage.Cancelled)
                SessionInstallBus.release(sessionId)
                return@withLock null
            }
            val intent = Intent(context, InstallResultReceiver::class.java)
            val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, pendingFlags)
            val events = SessionInstallBus.events(sessionId)
            try {
                session.commit(pending.intentSender)
            } catch (e: Exception) {
                DebugLog.log("Installer", "Session commit() unexpected error: ${e.message}")
                runCatching { session.abandon() }
                SessionInstallBus.release(sessionId)
                return@withLock null
            }
            CommittedSession(sessionId, session, events)
        } ?: return InstallSessionResult(false)

        val sessionId = committed.sessionId
        val sess = committed.session
        val bus = committed.events
        var deferred = false
        try {
            val evt = withTimeout(180_000) { bus.first() }

            if (evt.status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val confirm = evt.confirmIntent ?: run {
                    DebugLog.log("Installer", "User action required but no confirm intent for $packageName")
                    emitStage(packageName, TaskStage.Finished(false))
                    return InstallSessionResult(false)
                }
                emitStage(packageName, TaskStage.NeedsConfirmation(confirm))
                if (!AppVisibility.isForeground) {
                    deferred = true
                    deferredSessions[packageName] = sessionId
                    DebugLog.log("Installer", "Deferring confirmation for $packageName (app in background)")
                    val label = runCatching {
                        context.packageManager.getApplicationLabel(
                            context.packageManager.getApplicationInfo(packageName, 0)
                        ).toString()
                    }.getOrDefault(packageName)
                    UpdateNotifications.notifyNeedsConfirmation(context, packageName, label, confirm)
                    scope.launch {
                        val deferredEvt = withTimeoutOrNull(DEFERRED_CONFIRM_TIMEOUT_MS) {
                            bus.first { it.status != PackageInstaller.STATUS_PENDING_USER_ACTION }
                        }
                        finishDeferred(packageName, sessionId, deferredEvt, confirm)
                    }
                    return InstallSessionResult(false, deferred = true)
                }
                val sent = runCatching {
                    val options = balStartOptions()
                    if (options != null) {
                        confirm.send(context, 0, null, null, null, null, options)
                    } else {
                        confirm.send()
                    }
                }
                if (sent.isFailure) {
                    DebugLog.log("Installer", "Confirmation launch failed for $packageName: ${sent.exceptionOrNull()?.message}")
                    setError(packageName, "Couldn't open the system confirmation dialog.")
                    emitStage(packageName, TaskStage.Finished(false))
                    return InstallSessionResult(false)
                }
                val finalEvt = try {
                    withTimeout(300_000L) {
                        bus.first { it.status != PackageInstaller.STATUS_PENDING_USER_ACTION }
                    }
                } catch (_: TimeoutCancellationException) {
                    DebugLog.log("Installer", "Timed out waiting for user confirmation for $packageName")
                    emitStage(packageName, TaskStage.Finished(false))
                    return InstallSessionResult(false)
                }
                if (finalEvt.status == PackageInstaller.STATUS_SUCCESS) {
                    clearError(packageName)
                    emitStage(packageName, TaskStage.Finished(true))
                    return InstallSessionResult(true)
                }
                if (finalEvt.status == PackageInstaller.STATUS_FAILURE_ABORTED &&
                    (finalEvt.message?.contains("INSTALL_FAILED_VERIFICATION_FAILURE") == true)
                ) {
                    DebugLog.log("Installer", "Verification failure for $packageName, trying legacy install")
                    return InstallSessionResult(installSystem(file, packageName))
                }
                if (isUserCancelled(finalEvt.status)) {
                    emitStage(packageName, TaskStage.Cancelled)
                    return InstallSessionResult(false, wasCancelledByUser = true)
                }
                val msg = friendlyFromPackageInstaller(finalEvt.status, finalEvt.message, finalEvt.otherPackage)
                setError(packageName, msg)
                emitStage(packageName, TaskStage.Finished(false))
                return InstallSessionResult(false)
            }

            if (evt.status == PackageInstaller.STATUS_FAILURE_ABORTED &&
                (evt.message?.contains("INSTALL_FAILED_VERIFICATION_FAILURE") == true)
            ) {
                DebugLog.log("Installer", "Verification failure for $packageName, trying legacy install")
                return InstallSessionResult(installSystem(file, packageName))
            }

            return if (evt.status == PackageInstaller.STATUS_SUCCESS) {
                clearError(packageName)
                InstallSessionResult(true)
            } else if (isUserCancelled(evt.status)) {
                emitStage(packageName, TaskStage.Cancelled)
                InstallSessionResult(false, wasCancelledByUser = true)
            } else {
                val msg = friendlyFromPackageInstaller(evt.status, evt.message, evt.otherPackage)
                setError(packageName, msg)
                InstallSessionResult(false)
            }
        } finally {
            runCatching { sess.close() }
            if (!deferred) SessionInstallBus.release(sessionId)
        }
    }

    private suspend fun installSessionFromFile(
        file: File,
        packageName: String,
        expectedSha256: String = "",
    ): InstallSessionResult = installSessionFromFileInternal(file, packageName, expectedSha256) { params ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canDoUnattendedUpdate(packageName)) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
    }

    private fun balStartOptions(): Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return try {
            ActivityOptions.makeBasic().apply {
                if (Build.VERSION.SDK_INT >= 36) {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                    )
                } else {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
            }.toBundle()
        } catch (_: Throwable) {
            null
        }
    }

    private fun finishDeferred(
        packageName: String,
        sessionId: Int,
        evt: InstallEvent?,
        confirm: PendingIntent
    ) {
        deferredSessions.remove(packageName)
        val current = _tasks.value[packageName]
        if (current !is TaskStage.NeedsConfirmation || current.intent != confirm) {
            runCatching { UpdateNotifications.cancelNeedsConfirmation(context, packageName) }
            SessionInstallBus.release(sessionId)
            return
        }
        when {
            evt == null -> emitStage(packageName, TaskStage.Finished(false))
            evt.status == PackageInstaller.STATUS_SUCCESS -> {
                clearError(packageName)
                emitStage(packageName, TaskStage.Finished(true))
            }
            isUserCancelled(evt.status) -> emitStage(packageName, TaskStage.Cancelled)
            else -> {
                setError(
                    packageName,
                    friendlyFromPackageInstaller(evt.status, evt.message, evt.otherPackage)
                )
                emitStage(packageName, TaskStage.Finished(false))
            }
        }
        UpdateNotifications.cancelNeedsConfirmation(context, packageName)
        SessionInstallBus.release(sessionId)
    }

    private fun canDoUnattendedUpdate(packageName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val installed = runCatching {
            context.packageManager.getInstallSourceInfo(packageName)
        }.getOrNull() ?: return false
        val ours = context.packageName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            installed.updateOwnerPackageName == ours
        ) return true
        return installed.installingPackageName == ours
    }

    private fun isUserCancelled(status: Int): Boolean =
        status == PackageInstaller.STATUS_FAILURE_ABORTED

    private suspend fun installRootStream(file: File, packageName: String): Boolean {
        val size = file.length().coerceAtLeast(1L)
        return executeWithProcess(
            packageName = packageName,
            processBuilder = {
                try {
                    Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd package install -r -S $size"))
                } catch (e: Exception) {
                    DebugLog.log("Installer", "Failed to start root process: ${e.message}")
                    null
                }
            },
            pipeData = { process ->
                try {
                    FileInputStream(file).use { fis ->
                        process.outputStream.use { os ->
                            pipeWithProgress(fis, os, size, packageName)
                        }
                    }
                    true
                } catch (e: Exception) {
                    DebugLog.log("Installer", "Root install pipe failed: ${e.message}")
                    false
                }
            }
        )
    }

    private suspend fun installShizukuStream(file: File, packageName: String): Boolean {
        if (!Shizuku.pingBinder()) {
            DebugLog.log("Installer", "Shizuku not available")
            return false
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            if (!requestShizukuPermission()) {
                DebugLog.log("Installer", "Shizuku permission denied")
                return false
            }
        }
        val size = file.length().coerceAtLeast(1L)
        return executeWithProcess(
            packageName = packageName,
            processBuilder = {
                try {
                    shizukuNewProcess(arrayOf("cmd", "package", "install", "-r", "-S", size.toString()))
                } catch (e: Exception) {
                    DebugLog.log("Installer", "Failed to start Shizuku process: ${e.message}")
                    null
                }
            },
            pipeData = { process ->
                try {
                    FileInputStream(file).use { fis ->
                        process.outputStream.use { os ->
                            pipeWithProgress(fis, os, size, packageName)
                        }
                    }
                    true
                } catch (e: Exception) {
                    DebugLog.log("Installer", "Shizuku install pipe failed: ${e.message}")
                    false
                }
            }
        )
    }

    private suspend fun requestShizukuPermission(timeoutMs: Long = 15_000): Boolean {
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        val deferred = CompletableDeferred<Boolean>()
        val listener = Shizuku.OnRequestPermissionResultListener { _, res ->
            deferred.complete(res == PackageManager.PERMISSION_GRANTED)
        }
        Shizuku.addRequestPermissionResultListener(listener)
        Shizuku.requestPermission(0)
        val granted = runCatching { withTimeout(timeoutMs) { deferred.await() } }.getOrDefault(false)
        Shizuku.removeRequestPermissionResultListener(listener)
        return granted
    }

    @Suppress("UNCHECKED_CAST")
    private fun shizukuNewProcess(cmd: Array<String>, env: Array<String>? = null, dir: String? = null): Process? = try {
        val m: Method = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        m.invoke(null, cmd, env, dir) as Process
    } catch (_: Exception) { null }

    private suspend fun installDhizukuSessionFromFile(
        file: File,
        packageName: String,
        expectedSha256: String = "",
    ): InstallSessionResult {
        val okInit = runCatching { Dhizuku.init(context) }.getOrDefault(false)
        if (!okInit) {
            DebugLog.log("Installer", "Dhizuku not available")
            setError(packageName, context.getString(R.string.dhizuku_not_available))
            return InstallSessionResult(false)
        }

        if (!runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)) {
            val granted = requestDhizukuPermission()
            if (!granted) {
                DebugLog.log("Installer", "Dhizuku permission denied")
                setError(packageName, context.getString(R.string.dhizuku_permission_denied))
                return InstallSessionResult(false)
            }
        }

        return installSessionFromFileInternal(
            file = file,
            packageName = packageName,
            expectedSha256 = expectedSha256
        ) { params ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canDoUnattendedUpdate(packageName)) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
    }

    private suspend fun requestDhizukuPermission(timeoutMs: Long = 15_000): Boolean {
        if (runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)) return true

        val deferred = CompletableDeferred<Boolean>()

        val listener = object : DhizukuRequestPermissionListener() {
            @Throws(RemoteException::class)
            override fun onRequestPermission(grantResult: Int) {
                deferred.complete(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }

        runCatching {
            Dhizuku.requestPermission(listener)
        }.onFailure {
            DebugLog.log("Installer", "Dhizuku.requestPermission failed: ${it.message}")
            deferred.complete(false)
        }

        return runCatching { withTimeout(timeoutMs) { deferred.await() } }.getOrDefault(false)
    }

    private fun pipeWithProgress(src: FileInputStream, dst: OutputStream, total: Long, packageName: String) {
        val buf = ByteArray(STREAM_BUF)
        var written = 0L
        var r = src.read(buf)
        while (r != -1) {
            if (isCancelled(packageName)) return
            dst.write(buf, 0, r)
            written += r
            val p = (written.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            emitStage(packageName, TaskStage.Installing(p))
            r = src.read(buf)
        }
        dst.flush()
    }

    private fun scheduleCleanup(file: File) {
        scope.launch { delay(120_000); runCatching { if (file.exists()) file.delete() } }
    }

    fun pruneCache() {
        scope.launch {
            val cutoff = System.currentTimeMillis() - CACHE_EXPIRY_HOURS * 60L * 60L * 1000L
            val files = getBaseCacheDir().listFiles()?.sortedByDescending { it.lastModified() } ?: return@launch
            var kept = 0L
            files.forEach { f ->
                val expired = f.lastModified() < cutoff
                val overCap = kept + f.length() > CACHE_MAX_BYTES
                if (expired || overCap) {
                    runCatching { f.delete() }
                } else {
                    kept += f.length()
                }
            }
        }
    }
}

private fun Process.isAliveCompat(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        this.isAlive
    } else {
        try {
            exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }
}

private fun Process.destroyForciblyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        this.destroyForcibly()
    } else {
        this.destroy()
        try {
            val pidField = this.javaClass.getDeclaredField("pid")
            pidField.isAccessible = true
            val pid = pidField.getInt(this)
            Runtime.getRuntime().exec("kill -9 $pid")
        } catch (e: Exception) {
            DebugLog.log("Installer", "Force kill failed: ${e.message}")
        }
    }
}

private fun friendlyPmFailureFromToken(token: String, detail: String? = null): String {
    val t = token.uppercase()
    return when {
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in t || "SIGNATURE" in t && "MISMATCH" in t ->
            "Update blocked: the installed app is signed with a different key. Uninstall the current app first (this will remove its data)."
        "INSTALL_FAILED_VERSION_DOWNGRADE" in t || "DOWNGRADE" in t ->
            "Update failed: a newer version is already installed."
        "INSUFFICIENT_STORAGE" in t || "NO_SPACE" in t ->
            "Installation failed: not enough storage space."
        "INVALID_APK" in t || "PARSE" in t ->
            "Installation failed: the APK is invalid or corrupted."
        "CONFLICTING_PROVIDER" in t ->
            "Installation failed: a conflicting content provider is already installed."
        "DUPLICATE_PERMISSION" in t ->
            "Installation failed: duplicate permission definition."
        "ABORTED" in t || "CANCELLED" in t || "CANCELED" in t ->
            "Installation cancelled."
        else -> detail?.takeIf { it.isNotBlank() } ?: "Installation failed."
    }
}

private fun friendlyFromPackageInstaller(status: Int, msg: String?, other: String?): String {
    // Prefer explicit INSTALL_FAILED_* codes in msg if present
    val token = msg?.substringAfter("[")?.substringBefore("]") ?: msg ?: ""
    return friendlyPmFailureFromToken(token, msg)
}
