package org.lumiax.runtimes.silverlight.host

import org.lumiax.vfs.VirtualFileSystem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Properties

enum class ApplicationLifecycleState {
    CREATED,
    LAUNCHING,
    RUNNING,
    DEACTIVATED,
    CLOSED,
    FAULTED,
}

/** Contract for a Windows Phone Silverlight application's lifecycle transitions (Phase 5). */
interface SilverlightLifecycle {
    val state: ApplicationLifecycleState
    val lastError: String?

    fun onLaunching()
    fun onActivated()
    fun onDeactivated()
    fun onClosing()
    fun onUnhandledException(message: String)
}

class DefaultSilverlightLifecycle : SilverlightLifecycle {
    private val listeners = ArrayList<(ApplicationLifecycleState) -> Unit>()

    override var state: ApplicationLifecycleState = ApplicationLifecycleState.CREATED
        private set

    override var lastError: String? = null
        private set

    fun addListener(listener: (ApplicationLifecycleState) -> Unit) {
        listeners += listener
    }

    override fun onLaunching() {
        check(state == ApplicationLifecycleState.CREATED) { "Cannot launch from state $state" }
        transition(ApplicationLifecycleState.LAUNCHING)
        transition(ApplicationLifecycleState.RUNNING)
    }

    override fun onActivated() {
        check(state == ApplicationLifecycleState.DEACTIVATED || state == ApplicationLifecycleState.RUNNING) {
            "Cannot activate from state $state"
        }
        transition(ApplicationLifecycleState.RUNNING)
    }

    override fun onDeactivated() {
        if (state == ApplicationLifecycleState.RUNNING) {
            transition(ApplicationLifecycleState.DEACTIVATED)
        }
    }

    override fun onClosing() {
        if (state != ApplicationLifecycleState.CLOSED) {
            transition(ApplicationLifecycleState.CLOSED)
        }
    }

    override fun onUnhandledException(message: String) {
        lastError = message
        transition(ApplicationLifecycleState.FAULTED)
    }

    private fun transition(next: ApplicationLifecycleState) {
        state = next
        for (listener in listeners) listener(next)
    }
}

/** Contract for UI-thread work scheduling (`System.Windows.Threading.Dispatcher`). */
interface SilverlightDispatcher {
    val pendingCount: Int

    fun checkAccess(): Boolean
    fun beginInvoke(action: () -> Unit)

    /** Executes queued callbacks up to [maxTasks] and returns how many ran. */
    fun drain(maxTasks: Int = DEFAULT_MAX_DRAIN_TASKS): Int

    /**
     * Runs exactly one queued callback if any is pending and returns whether one ran. Used for
     * cooperative scheduling: a guest "thread" that would block lets other queued work run first.
     */
    fun runNext(): Boolean = false

    /** Blocks the owner thread up to [timeoutMs] until work is queued (e.g. by a host I/O thread). */
    fun awaitWork(timeoutMs: Long): Boolean = pendingCount > 0

    companion object {
        const val DEFAULT_MAX_DRAIN_TASKS = 1024
    }
}

class QueueSilverlightDispatcher(
    private val ownerThreadProvider: () -> Thread = Thread::currentThread,
) : SilverlightDispatcher {
    @Volatile private var ownerThread: Thread = ownerThreadProvider()

    /** Transfer after the previous owner has stopped executing the session. */
    internal fun claimCurrentThread() { ownerThread = Thread.currentThread() }
    private val queue = ArrayDeque<() -> Unit>()

    override val pendingCount: Int
        get() = synchronized(queue) { queue.size }

    override fun checkAccess(): Boolean = Thread.currentThread() === ownerThread

    override fun beginInvoke(action: () -> Unit) {
        synchronized(queue) {
            queue.addLast(action)
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (queue as java.lang.Object).notifyAll()
        }
    }

    override fun awaitWork(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return pendingCount > 0
        synchronized(queue) {
            if (queue.isNotEmpty()) return true
            try {
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (queue as java.lang.Object).wait(timeoutMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return queue.isNotEmpty()
        }
    }

    override fun runNext(): Boolean {
        if (!checkAccess()) return false
        val next = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() } ?: return false
        next.invoke()
        return true
    }

    override fun drain(maxTasks: Int): Int {
        check(checkAccess()) { "Dispatcher must drain on its owner thread" }
        require(maxTasks > 0) { "maxTasks must be positive" }
        var executed = 0
        // One failing task (e.g. a guest thread that gave up waiting) must not strand the
        // rest of the queue; keep draining and report the first failure afterwards.
        var firstError: Throwable? = null
        while (executed < maxTasks) {
            val next = synchronized(queue) {
                if (queue.isEmpty()) null else queue.removeFirst()
            } ?: break
            try {
                next.invoke()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            executed++
        }
        if (synchronized(queue) { queue.isNotEmpty() }) {
            throw IllegalStateException("Dispatcher task limit ($maxTasks) exceeded in one cycle")
        }
        firstError?.let { throw it }
        return executed
    }
}

data class NavigationEntry(
    val sourceUri: String,
    val pagePath: String,
    val queryString: Map<String, String>,
)

/** Contract for `System.Windows.Navigation.NavigationService` and `PhoneApplicationFrame`. */
interface SilverlightNavigationService {
    val current: NavigationEntry?
    val currentSource: String?
    val canGoBack: Boolean
    val backStack: List<NavigationEntry>
    /** `System.Windows.Navigation.NavigationMode` ordinal (`0 = New`, `1 = Back`). */
    val lastNavigationMode: Int
        get() = 0

    fun navigate(uri: String): Boolean
    fun goBack(): Boolean
    fun removeBackEntry(): NavigationEntry? = null
}

class DefaultSilverlightNavigationService(
    private val onNavigateHandler: (NavigationEntry) -> Boolean = { true },
) : SilverlightNavigationService {
    private val history = ArrayDeque<NavigationEntry>()

    override var current: NavigationEntry? = null
        private set

    override var lastNavigationMode: Int = 0
        private set

    override val currentSource: String?
        get() = current?.sourceUri

    override val canGoBack: Boolean
        get() = history.isNotEmpty()

    override val backStack: List<NavigationEntry>
        get() = history.toList()

    override fun navigate(uri: String): Boolean {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return false
        val entry = parseUri(trimmed)
        val previous = current
        val prevMode = lastNavigationMode
        val savedHistory = history.toList()
        if (previous != null) {
            history.addFirst(previous)
        }
        current = entry
        lastNavigationMode = 0 // NavigationMode.New
        val accepted = try {
            onNavigateHandler(entry)
        } catch (e: RuntimeException) {
            current = previous
            lastNavigationMode = prevMode
            history.clear()
            history.addAll(savedHistory)
            throw e
        }
        if (!accepted) {
            current = previous
            lastNavigationMode = prevMode
            history.clear()
            history.addAll(savedHistory)
            return false
        }
        return true
    }

    override fun goBack(): Boolean {
        if (history.isEmpty()) return false
        val target = history.removeFirst()
        val previous = current
        val prevMode = lastNavigationMode
        current = target
        lastNavigationMode = 1 // NavigationMode.Back
        val accepted = try {
            onNavigateHandler(target)
        } catch (e: RuntimeException) {
            current = previous
            lastNavigationMode = prevMode
            history.addFirst(target)
            throw e
        }
        if (!accepted) {
            current = previous
            lastNavigationMode = prevMode
            history.addFirst(target)
            return false
        }
        return true
    }

    override fun removeBackEntry(): NavigationEntry? =
        if (history.isEmpty()) null else history.removeFirst()

    companion object {
        fun parseUri(rawUri: String): NavigationEntry {
            val queryIdx = rawUri.indexOf('?')
            val rawPath = if (queryIdx >= 0) rawUri.substring(0, queryIdx) else rawUri
            val rawQuery = if (queryIdx >= 0) rawUri.substring(queryIdx + 1) else ""
            val componentMarker = ";component/"
            val compIdx = rawPath.indexOf(componentMarker, ignoreCase = true)
            val normalizedPath = if (compIdx >= 0) {
                rawPath.substring(compIdx + componentMarker.length)
            } else {
                rawPath
            }.replace('\\', '/').trimStart('/')

            val query = LinkedHashMap<String, String>()
            if (rawQuery.isNotEmpty()) {
                for (pair in rawQuery.split('&')) {
                    if (pair.isBlank()) continue
                    val eq = pair.indexOf('=')
                    val key = if (eq >= 0) decode(pair.substring(0, eq)) else decode(pair)
                    val value = if (eq >= 0) decode(pair.substring(eq + 1)) else ""
                    query[key] = value
                }
            }
            return NavigationEntry(
                sourceUri = if (rawUri.startsWith('/')) rawUri else "/$rawUri",
                pagePath = normalizedPath,
                queryString = query,
            )
        }

        private fun decode(part: String): String =
            try {
                URLDecoder.decode(part, StandardCharsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                part
            }
    }
}

/**
 * Per-application IsolatedStorage implementation (`IsolatedStorageSettings` +
 * `IsolatedStorageFile`) backed by LumiaX's [VirtualFileSystem].
 */
class VfsIsolatedStorage(
    private val vfs: VirtualFileSystem,
    productId: String,
) {
    private val safeId = productId
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trim('_')
        .ifEmpty { "default" }
    private val baseDir = "userdata/$safeId/isolated-storage"
    private val settingsFile = "$baseDir/settings.properties"
    private val filesDir = "$baseDir/files"

    private val settingsMap = LinkedHashMap<String, Any?>()

    init {
        vfs.mkdirs(filesDir)
        loadSettings()
    }

    val settingsKeys: Set<String>
        get() = settingsMap.keys.toSet()

    val settingsCount: Int
        get() = settingsMap.size

    fun containsSetting(key: String): Boolean = settingsMap.containsKey(key)

    fun getSetting(key: String): Any? = settingsMap[key]

    fun setSetting(key: String, value: Any?) {
        settingsMap[key] = value
    }

    fun addSetting(key: String, value: Any?) {
        require(!settingsMap.containsKey(key)) { "Key already exists in IsolatedStorageSettings: $key" }
        settingsMap[key] = value
    }

    fun removeSetting(key: String): Boolean = settingsMap.remove(key) != null

    fun clearSettings() {
        settingsMap.clear()
    }

    fun saveSettings() {
        val props = Properties()
        for ((key, value) in settingsMap) {
            val encoded = when (value) {
                null -> "null:"
                is Int -> "i32:$value"
                is Long -> "i64:$value"
                is Double -> "f64:$value"
                is Float -> "f64:${value.toDouble()}"
                is Boolean -> "bool:$value"
                else -> "str:$value"
            }
            props.setProperty(key, encoded)
        }
        val out = ByteArrayOutputStream()
        props.store(out, "LumiaX IsolatedStorageSettings")
        val staging = "$baseDir/settings.properties.tmp"
        vfs.write(staging, out.toByteArray())
        vfs.move(staging, settingsFile)
    }

    private fun loadSettings() {
        if (!vfs.exists(settingsFile)) return
        val props = Properties()
        props.load(ByteArrayInputStream(vfs.read(settingsFile)))
        for (name in props.stringPropertyNames().sorted()) {
            val raw = props.getProperty(name) ?: continue
            val colon = raw.indexOf(':')
            if (colon < 0) {
                settingsMap[name] = raw
                continue
            }
            val tag = raw.substring(0, colon)
            val payload = raw.substring(colon + 1)
            settingsMap[name] = when (tag) {
                "null" -> null
                "i32" -> payload.toIntOrNull() ?: 0
                "i64" -> payload.toLongOrNull() ?: 0L
                "f64" -> payload.toDoubleOrNull() ?: 0.0
                "bool" -> payload.toBooleanStrictOrNull() ?: false
                else -> payload
            }
        }
    }

    fun fileExists(relativePath: String): Boolean {
        val resolved = resolveFile(relativePath)
        return vfs.exists(resolved) && !vfs.isDirectory(resolved)
    }

    fun directoryExists(relativePath: String): Boolean {
        val resolved = resolveFile(relativePath)
        return vfs.exists(resolved) && vfs.isDirectory(resolved)
    }

    fun createDirectory(relativePath: String) {
        vfs.mkdirs(resolveFile(relativePath))
    }

    fun writeFile(relativePath: String, bytes: ByteArray) {
        vfs.write(resolveFile(relativePath), bytes)
    }

    fun readFile(relativePath: String): ByteArray = vfs.read(resolveFile(relativePath))

    fun deleteFile(relativePath: String) {
        val resolved = resolveFile(relativePath)
        if (vfs.exists(resolved) && !vfs.isDirectory(resolved)) {
            vfs.delete(resolved)
        }
    }

    private fun resolveFile(relativePath: String): String {
        val clean = relativePath.replace('\\', '/').trimStart('/')
        require(clean.isNotEmpty() && !clean.split('/').any { it == ".." || it.contains(':') }) {
            "Invalid IsolatedStorage path: $relativePath"
        }
        return "$filesDir/$clean"
    }
}
