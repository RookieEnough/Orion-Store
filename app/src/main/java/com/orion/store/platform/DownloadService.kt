package com.orion.store.platform

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.orion.store.R
import com.orion.store.data.Net
import com.orion.store.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.orion.store.data.HostTokens
import com.orion.store.data.OrbitApp
import com.orion.store.data.OrbitSource
import com.orion.store.data.Orbit
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLongArray

enum class DlStatus { RUNNING, SUCCESSFUL, FAILED }
data class Dl(
    val fileName: String,
    val progress: Int = 0,
    val status: DlStatus = DlStatus.RUNNING,
    /** Started, but still waiting for a free download slot. */
    val queued: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

/** Download engine ported from AppTrackerPlugin.DownloadTask: Range resume, 3 retries, html/4xx fail fast, .tmp then rename.
 *  Big files from servers that take ranges come down over [PARTS] connections at once: CDNs like GitHub's cap speed per connection. */
object Downloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val calls = ConcurrentHashMap<String, Call>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private lateinit var app: Context
    private var wake: PowerManager.WakeLock? = null
    private val client by lazy {
        Net.client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).connectTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor(AssetAuthGuard()).build()
    }
    /** HTTP/2 would multiplex the parts onto one connection, which is exactly the cap being dodged. */
    private val h1 by lazy { client.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build() }
    private const val PARTS = 4
    private const val MIN_SPLIT = 4L shl 20
    val state = MutableStateFlow<Map<String, Dl>>(emptyMap())
    private val gate = DownloadGate(Settings().maxDownloads)
    /** How many downloads run at once. The others wait for their turn. */
    var limit by gate::limit
    private enum class R { OK, RETRY, FATAL }

    /** A file coming down in [PARTS] parts and how far each one got. It stays after a failed download, so the next try
     *  fetches only what is missing. A restart of Orion forgets it, and [init] then deletes the file it belongs to. */
    private class Parts(val url: String, val tag: String?, val total: Long) {
        private val step = total / PARTS
        private val got = AtomicLongArray(PARTS)
        fun end(i: Int) = if (i == PARTS - 1) total - 1 else (i + 1) * step - 1
        fun next(i: Int) = i * step + got.get(i)
        fun add(i: Int, n: Int) { got.addAndGet(i, n.toLong()) }
        fun done() = (0 until PARTS).sumOf { got.get(it) }
        fun missing() = (0 until PARTS).filter { next(it) <= end(it) }
        /** Whether the server still has the same file. Without a tag to tell, the link has to be the same one. */
        fun fits(url: String, tag: String?, total: Long) = total == this.total && tag == this.tag && (tag != null || url == this.url)
    }
    private val parts = ConcurrentHashMap<String, Parts>()
    private fun partsFile(name: String) = File(dir(), "$name.parts")
    /** Which file a half-finished `.tmp` belongs to. On disk, because the `.tmp` outlives a restart of Orion too. */
    private class Origin(val tag: String, val total: Long, val link: String) {
        /** Without a tag to tell, the link has to be the same one, as in [Parts.fits]. */
        fun fits(url: String) = tag.isNotEmpty() || link == linkId(url)
        /** Whether [r] continues this file from byte [at]. A server that leaves something out is not held against it. */
        fun continues(r: Response, at: Long): Boolean {
            val now = tagOf(r); val size = totalOf(r); val from = r.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.trim()?.toLongOrNull()
            return (now == null || tag.isEmpty() || now == tag) && (size == null || total <= 0 || size == total) && (from == null || from == at)
        }
        fun save(f: File) = f.writeText("$tag\n$total\n$link")
        companion object {
            fun read(f: File): Origin? = runCatching { f.readLines().let { Origin(it[0], it[1].toLong(), it[2]) } }.getOrNull()
            /** Hashed: a signed link can carry a secret, and the downloads folder is not private on older phones. */
            fun linkId(url: String) = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
    private fun originFile(name: String) = File(dir(), "$name.tmp.origin")
    private fun dropTemp(name: String) { File(dir(), "$name.tmp").delete(); originFile(name).delete() }
    private fun tagOf(r: Response) = r.header("ETag") ?: r.header("Last-Modified")
    private fun totalOf(r: Response) = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
    private fun dropParts(name: String) { parts.remove(name); partsFile(name).delete() }

    /** For entry points that start without the store (the APK installer sheet): the folder only, no cleanup of other downloads. */
    fun attach(ctx: Context) { if (!::app.isInitialized) app = ctx.applicationContext }

    fun init(ctx: Context, keep: String?) {
        app = ctx.applicationContext
        runCatching {
            File(dir(), ".nomedia").createNewFile()
            dir().listFiles { f -> f.name.startsWith("OrionStore_") && f.name.endsWith(".apk") && f.name != keep && !jobs.containsKey(f.name) }?.forEach { it.delete() }
            dir().listFiles { f -> f.name.endsWith(".parts") && f.name.removeSuffix(".parts").let { !jobs.containsKey(it) && !parts.containsKey(it) } }?.forEach { it.delete() }
        }
    }

    fun dir(): File = (app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(app.filesDir, "downloads")).apply { mkdirs() }
    fun io(block: () -> Unit) { scope.launch { runCatching(block) } }

    fun file(name: String?): File? {
        if (name.isNullOrBlank() || name == "." || name == ".." || '/' in name || '\\' in name) return null
        val d = dir().canonicalFile; val f = File(d, name).canonicalFile
        return f.takeIf { it.parentFile == d }
    }

    fun active(): List<String> = ArrayList(jobs.keys)

    /** [urgent] skips the queue: a required Orion update must not wait for other downloads. */
    @OptIn(DelicateCoroutinesApi::class)
    fun start(url: String, fileName: String, urgent: Boolean = false): String {
        if (file(fileName) == null) throw NativeError("INVALID_FILE_NAME")
        if (jobs.containsKey(fileName)) return fileName
        cancelled -= fileName
        state.update { it + (fileName to Dl(fileName)) }
        if (wake == null) wake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Orion:DownloadLock").apply { setReferenceCounted(false) }
        stayAwake()
        val turn = if (urgent) null else gate.join()
        // Atomic: a download cancelled before its first step still runs its cleanup and gives its place back
        jobs[fileName] = scope.launch(start = CoroutineStart.ATOMIC) { run(url, fileName, turn) }
        DownloadService.sync(app)
        return fileName
    }

    private fun stayAwake() { wake?.acquire(30 * 60 * 1000L) }

    fun cancel(fileName: String) {
        if (!jobs.containsKey(fileName)) throw NativeError("INVALID_DOWNLOAD_ID")
        cancelled += fileName; calls.keys.filter { it == fileName || it.startsWith("$fileName#") }.forEach { calls.remove(it)?.cancel() }; jobs[fileName]?.cancel()
    }

    /** getDownloadProgress semantics: active → RUNNING/FAILED, else SUCCESSFUL only when the file exists and is non-empty. */
    fun status(fileName: String): Dl = state.value[fileName]?.takeIf { it.status != DlStatus.SUCCESSFUL }
        ?: file(fileName)?.takeIf { it.exists() && it.length() > 0 }?.let { Dl(fileName, 100, DlStatus.SUCCESSFUL) } ?: Dl(fileName, 0, DlStatus.FAILED)

    fun forget(fileName: String) = state.update { it - fileName }

    private fun set(name: String, fn: (Dl) -> Dl) = state.update { m -> m[name]?.let { m + (name to fn(it)) } ?: m }

    private suspend fun run(url: String, name: String, turn: Deferred<Unit>?) {
        var result = R.RETRY
        try {
            if (turn == null) result = fetch(url, name)
            else gate.withSlot(turn, onWait = { set(name) { it.copy(queued = true) } }) {
                set(name) { it.copy(queued = false) }
                // The time spent waiting does not count against the 30 minutes
                stayAwake()
                result = fetch(url, name)
            }
        } finally {
            calls.keys.filter { it == name || it.startsWith("$name#") }.forEach { calls.remove(it) }
            // Only a finished (or cancelled) download gives up its parts: a failed one keeps them so the next try fetches only the rest.
            if (result == R.OK || name in cancelled) dropParts(name)
            if (name in cancelled) { dropTemp(name); forget(name) }
            else set(name) { if (result == R.OK) it.copy(progress = 100, status = DlStatus.SUCCESSFUL) else it.copy(status = DlStatus.FAILED) }
            // Publish final status and part cleanup before dropping from active() so observers never see a stale RUNNING state.
            jobs.remove(name)
            if (jobs.isEmpty()) wake?.takeIf { it.isHeld }?.release()
        }
    }

    private suspend fun fetch(url: String, name: String): R {
        var result = R.RETRY; var tries = 0
        while (tries < 3 && name !in cancelled) {
            result = runCatching { attempt(url, name) }.getOrDefault(R.RETRY)
            if (result != R.RETRY || name in cancelled) break
            tries++; delay(tries * 2000L)
        }
        return result
    }

    /** A link may end in `#<page address>`: that page is sent as the Referer (the fragment itself is never part of the request). */
    private fun req(url: String) = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 13) Chrome/110.0.0.0").header("Accept-Encoding", "identity").also { b ->
        url.substringAfter('#', "").takeIf { it.startsWith("http") }?.let { b.header("Referer", it) }
    }

    /** Probes a download URL for its byte size via HEAD, falling back to a 1-byte Range request. */
    suspend fun probeSize(url: String): Long? = withContext(Dispatchers.IO) {
        if (!url.startsWith("http", ignoreCase = true)) return@withContext null
        runCatching {
            client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
                .newCall(req(url).head().build()).execute().use { r ->
                    if (r.code in 200..299) {
                        r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }?.let { return@withContext it }
                    }
                }
        }
        runCatching {
            client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
                .newCall(req(url).header("Range", "bytes=0-0").build()).execute().use { r ->
                    if (r.code == 206) {
                        r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.takeIf { it > 0L }?.let { return@withContext it }
                    }
                    if (r.code == 200) {
                        r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }?.let { return@withContext it }
                    }
                }
        }
        null
    }

    /** Null when the file is small or the server can't split it: the caller falls back to one stream. */
    private suspend fun split(url: String, name: String, fin: File): R? {
        val ref = url.substringAfter('#', "")
        var tag: String? = null
        val (real, total) = h1.newBuilder().readTimeout(12, TimeUnit.SECONDS).build().newCall(req(url).header("Range", "bytes=0-0").build()).also { calls[name] = it }.execute().use { r ->
            if (r.code != 206 || r.body.contentType()?.toString()?.contains("text/html") == true) return null
            tag = tagOf(r)
            r.request.url.toString() to (totalOf(r) ?: return null)
        }
        if (total < MIN_SPLIT) return null
        // Its own name, so a single-stream resume never mistakes a half-filled split file for a finished prefix
        val temp = partsFile(name)
        val file = parts[name]?.takeIf { it.fits(url, tag, total) && temp.length() == total } ?: run {
            dropParts(name)
            RandomAccessFile(temp, "rw").use { it.setLength(total) }
            Parts(url, tag, total).also { parts[name] = it }
        }
        val before = file.done(); val stalled = java.util.concurrent.atomic.AtomicBoolean(); val changed = java.util.concurrent.atomic.AtomicBoolean()
        val ok = coroutineScope {
            // Some servers (often what TVs reach through) accept the ranges and then send nothing: after 15 s without a byte, give up on the open connections
            val ticker = launch {
                var seen = -1L; var still = 0
                while (true) {
                    delay(500); val now = file.done(); set(name) { it.copy(progress = (now * 100 / total).toInt(), downloadedBytes = now, totalBytes = total) }
                    if (now == seen) { if (++still >= 30) { still = 0; stalled.set(true); calls.keys.filter { it.startsWith("$name#") }.forEach { calls.remove(it)?.cancel() } } } else { seen = now; still = 0 }
                }
            }
            val all = file.missing().map { i ->
                async(Dispatchers.IO) {
                    val end = file.end(i); var pos = file.next(i)
                    repeat(3) { t ->
                        runCatching {
                            h1.newCall(req(if (ref.isEmpty()) real else "$real#$ref").header("Range", "bytes=$pos-$end").build()).also { calls["$name#$i"] = it }.execute().use { r ->
                                if (r.code != 206) return@async false
                                val now = tagOf(r); val size = totalOf(r)
                                if (tag != null && now != null && now != tag || size != null && size != total) { changed.set(true); return@async false }
                                RandomAccessFile(temp, "rw").use { out ->
                                    out.seek(pos); val buf = ByteArray(1 shl 16); val inp = r.body.byteStream()
                                    while (pos <= end) {
                                        if (name in cancelled || stalled.get()) return@async false
                                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), end - pos + 1).toInt()); if (n < 0) break
                                        out.write(buf, 0, n); pos += n; file.add(i, n)
                                    }
                                    out.fd.sync()
                                }
                            }
                        }
                        if (pos > end) return@async true
                        if (name in cancelled || stalled.get()) return@async false
                        delay((t + 1) * 1000L)
                    }
                    false
                }
            }.awaitAll().all { it }
            ticker.cancel(); all
        }
        if (name in cancelled) return R.RETRY
        // Replaced on the server while the parts came down: they no longer belong together, and one plain stream takes over
        if (changed.get()) { dropParts(name); return null }
        // Parts broke off, but some data came: keep it, the next try asks only for the rest. If nothing came at all, splitting
        // does not work here and one plain stream takes over.
        if (!ok) return if (file.done() > before) R.RETRY else null
        fin.delete(); return if (temp.renameTo(fin)) R.OK else R.RETRY
    }
    private suspend fun attempt(url: String, name: String): R {
        val temp = File(dir(), "$name.tmp"); val fin = File(dir(), name)
        // Only a file that is known to be the same one is continued
        val origin = Origin.read(originFile(name))?.takeIf { it.fits(url) }
        if (origin == null) dropTemp(name)
        var existing = if (temp.exists()) temp.length() else 0L
        // A probe that times out or breaks falls through to the plain stream instead of retrying the split forever.
        // GitHub archive ZIPs do not support byte ranges and regenerate on each request, so skip the split probe.
        if (existing == 0L && "/archive/" !in url.lowercase()) for (round in 1..PARTS) {
            val r = runCatching { split(url, name, fin) }.getOrElse { if (parts.containsKey(name)) R.RETRY else null } ?: break
            // One round per part: a server that allows a single connection finishes one part each time
            if (r != R.RETRY || name in cancelled || round == PARTS) return r
            delay(1000)
        }
        val rb = req(url)
        if (existing > 0) {
            rb.header("Range", "bytes=$existing-")
            // The server then sends the whole file when it changed. Weak tags are not allowed here; the answer is checked below as well.
            origin?.tag?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }?.let { rb.header("If-Range", it) }
        }
        val call = client.newCall(rb.build()).also { calls[name] = it }
        call.execute().use { r ->
            if (existing > 0 && r.code == 416) { dropTemp(name); return R.RETRY }
            if (r.code == 408 || r.code == 429 || r.code >= 500) return R.RETRY
            if (r.code >= 400 || r.body.contentType()?.toString()?.contains("text/html") == true) return R.FATAL
            if (existing > 0 && r.code == 206 && origin?.continues(r, existing) != true) { dropTemp(name); return R.RETRY }
            // The server does send the file this way, so the parts are no longer needed
            dropParts(name)
            var total = r.body.contentLength(); val resume = r.code == 206
            if (resume) total += existing else existing = 0
            RandomAccessFile(temp, "rw").use { out ->
                if (resume) out.seek(existing) else { out.setLength(0); Origin(tagOf(r).orEmpty(), total, Origin.linkId(url)).save(originFile(name)) }
                val buf = ByteArray(1 shl 16); var dl = existing; var last = 0L
                r.body.byteStream().use { inp ->
                    while (true) {
                        if (name in cancelled || !scope.isActive) return R.RETRY
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); dl += n
                        val now = System.currentTimeMillis()
                        if (now - last > 500) { last = now; val p = if (total > 0) (dl * 100 / total).toInt().coerceIn(0, 100) else -1; set(name) { it.copy(progress = p, downloadedBytes = dl, totalBytes = if (total > 0) total else 0L) } }
                    }
                }
                out.fd.sync()
            }
            if (total > 0 && temp.length() < total) return R.RETRY
            fin.delete(); return if (temp.renameTo(fin)) { originFile(name).delete(); R.OK } else R.RETRY
        }
    }
}

/** Tokens that may ride along with a download, and only to the host or scoped repository they belong to. A redirect to another host loses them. */
object AssetAuth {
    @Volatile var github = ""
    @Volatile var gitlab = ""
    @Volatile var codeberg = ""
    @Volatile var repoTokens: Map<String, String> = emptyMap()
    @Volatile var gitlabHosts: Set<String> = setOf("gitlab.com")

    fun headers(url: String, host: String = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")): Map<String, String> {
        val h = host.lowercase().removePrefix("www.")
        val tokens = HostTokens(github, gitlab, codeberg, repoTokens)
        val scoped = Orbit.resolveTokenForUrl(url, tokens)
        return when {
            h == "api.github.com" && scoped.isNotEmpty() -> mapOf("Authorization" to "Bearer $scoped", "Accept" to "application/octet-stream")
            h == "codeberg.org" && scoped.isNotEmpty() -> mapOf("Authorization" to "token $scoped")
            scoped.isNotEmpty() && (h == "gitlab.com" || h in gitlabHosts) -> mapOf("PRIVATE-TOKEN" to scoped)
            else -> emptyMap()
        }
    }

    fun arm(s: Settings, orbit: List<OrbitApp>) {
        github = s.githubToken.trim(); gitlab = s.gitlabToken.trim(); codeberg = s.codebergToken.trim()
        val combined = LinkedHashMap<String, String>()
        s.repoTokens.forEach { (k, v) ->
            val nk = Orbit.normalizeTokenScope(k)
            if (nk.isNotEmpty() && v.isNotBlank()) combined[nk] = v.trim()
        }
        orbit.forEach { o ->
            if (o.token.isNotBlank()) {
                val nk = Orbit.normalizeTokenScope(o.url)
                if (nk.isNotEmpty()) combined[nk] = o.token.trim()
            }
        }
        repoTokens = combined
        gitlabHosts = orbit.mapNotNull { o ->
            if (Orbit.sourceOf(o.url) != OrbitSource.GITLAB) null else runCatching { java.net.URI(o.url).host?.lowercase() }.getOrNull()
        }.toSet() + "gitlab.com"
    }
}

private class AssetAuthGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val req = chain.request()
        val extra = AssetAuth.headers(req.url.toString(), req.url.host)
        val b = req.newBuilder()
        if (extra.isEmpty()) b.removeHeader("Authorization").removeHeader("PRIVATE-TOKEN")
        else extra.forEach { (k, v) -> b.header(k, v) }
        return chain.proceed(b.build())
    }
}

/** Foreground keep-alive for active downloads (channel orion_downloads_foreground, id 7301). */
class DownloadService : Service() {
    private val scope = MainScope()
    private var watch: Job? = null
    /** Running downloads and average progress, as last shown. */
    private var shown = 0 to 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { ServiceCompat.startForeground(this, ID, note(shown.first, shown.second), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) }.onFailure { stopSelf(); return START_NOT_STICKY }
        if (watch == null) watch = scope.launch {
            Downloads.state.collect { m ->
                val active = m.values.filter { it.status == DlStatus.RUNNING }
                if (active.isEmpty()) { ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }
                else {
                    val sized = active.filter { it.progress > 0 }
                    val avg = if (sized.isEmpty()) 0 else sized.sumOf { it.progress } / sized.size
                    // Several downloads report twice a second each. Only a notification that reads differently is posted.
                    val now = active.count { !it.queued } to avg
                    if (now != shown) {
                        shown = now
                        runCatching { NotificationManagerCompat.from(this@DownloadService).notify(ID, note(now.first, avg)) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun note(count: Int, avg: Int): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (count > 1) getString(R.string.dl_downloads_in_progress, count) else getString(R.string.dl_downloading))
            .setContentText(if (avg in 1..99) getString(R.string.dl_progress_background, avg) else getString(R.string.dl_will_keep_going_background))
            .setOnlyAlertOnce(true).setOngoing(true).setSilent(true).setCategory(NotificationCompat.CATEGORY_PROGRESS).setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, avg.coerceIn(0, 100), avg <= 0)
            .apply { launch?.let { setContentIntent(PendingIntent.getActivity(this@DownloadService, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } }
            .build()
    }

    companion object {
        const val CHANNEL = "orion_downloads_foreground"
        const val ID = 7301
        fun ensureChannel(ctx: Context) = NotificationManagerCompat.from(ctx).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW).setName(ctx.getString(R.string.dl_download_progress)).setShowBadge(false).build())
        fun sync(ctx: Context) { runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) } }
    }
}
