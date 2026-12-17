package org.lumiax.runtimes.silverlight.host

import org.lumiax.runtimes.silverlight.xaml.XamlNode

/**
 * Silverlight `Microsoft.Phone.Controls.WebBrowser` / `Windows.UI.Xaml.Controls.WebView`
 * contract bridge between guest CIL code and the host Android `WebView` backend.
 *
 * Preserves navigation history (`CanGoBack`/`CanGoForward`/`GoBack`/`GoForward`),
 * HTML string rendering (`NavigateToString`/`SaveToString`), JavaScript execution
 * (`IsScriptEnabled`/`InvokeScript`), and lifecycle callbacks (`Navigating`,
 * `Navigated`, `LoadCompleted`, `NavigationFailed`, `ScriptNotify`).
 */
class WebBrowserBridge(
    private val dispatcher: SilverlightDispatcher,
    private val onDiagnosticNote: (String) -> Unit = {},
) {
    data class BrowserState(
        val history: MutableList<String> = ArrayList(),
        var historyIndex: Int = -1,
        var savedHtml: String = "",
        var isNavigating: Boolean = false,
        val pendingScripts: MutableList<String> = ArrayList(),
    )

    private val states = LinkedHashMap<Int, BrowserState>()

    /** Callback wired by [SilverlightAppSession] to dispatch guest WebBrowser events. */
    var onDispatchEvent: ((node: XamlNode, eventName: String, handlerName: String?, uri: String?, detail: String?, cancelable: Boolean) -> Boolean)? = null

    /** Optional host JS evaluator (wired by Android WebView or unit test harness). */
    var onEvaluateScript: ((nodeId: Int, scriptName: String, args: List<String>) -> String?)? = null

    private fun stateFor(node: XamlNode): BrowserState = states.getOrPut(node.id) { BrowserState() }

    fun navigate(node: XamlNode, rawUri: String, postData: ByteArray? = null, additionalHeaders: String? = null): Boolean {
        val uri = resolveWithBase(node.browserBase, rawUri)
        if (uri.isBlank()) return false
        val cancelled = onDispatchEvent?.invoke(node, "Navigating", node.navigatingHandlerName, uri, null, true) == true
        if (cancelled) {
            onDiagnosticNote("WebBrowser.Navigating cancelled for $uri")
            return false
        }
        val st = stateFor(node)
        st.isNavigating = true
        if (st.historyIndex < st.history.lastIndex) {
            st.history.subList(st.historyIndex + 1, st.history.size).clear()
        }
        if (st.history.lastOrNull() != uri) {
            st.history.add(uri)
            st.historyIndex = st.history.lastIndex
        }
        node.navigateUri = uri
        node.htmlContent = null
        syncHistoryFlags(node, st)
        if (postData != null || !additionalHeaders.isNullOrBlank()) {
            onDiagnosticNote("WebBrowser.Navigate($uri) with custom POST/headers requested")
        }
        return true
    }

    fun navigateToString(node: XamlNode, html: String) {
        val st = stateFor(node)
        node.htmlContent = html
        st.savedHtml = html
        syncHistoryFlags(node, st)
    }

    fun goBack(node: XamlNode): Boolean {
        val st = stateFor(node)
        if (st.historyIndex <= 0) {
            syncHistoryFlags(node, st)
            return false
        }
        st.historyIndex--
        val target = st.history[st.historyIndex]
        node.navigateUri = target
        node.htmlContent = null
        node.browserCommandSeq++
        node.browserPendingCommand = "goBack"
        syncHistoryFlags(node, st)
        return true
    }

    fun goForward(node: XamlNode): Boolean {
        val st = stateFor(node)
        if (st.historyIndex >= st.history.lastIndex) {
            syncHistoryFlags(node, st)
            return false
        }
        st.historyIndex++
        val target = st.history[st.historyIndex]
        node.navigateUri = target
        node.htmlContent = null
        node.browserCommandSeq++
        node.browserPendingCommand = "goForward"
        syncHistoryFlags(node, st)
        return true
    }

    fun canGoBack(node: XamlNode): Boolean {
        val st = stateFor(node)
        return node.browserCanGoBack || st.historyIndex > 0
    }

    fun canGoForward(node: XamlNode): Boolean {
        val st = stateFor(node)
        return node.browserCanGoForward || st.historyIndex < st.history.lastIndex
    }

    fun saveToString(node: XamlNode): String {
        val st = states[node.id]
        return node.htmlContent?.takeIf { it.isNotEmpty() } ?: st?.savedHtml.orEmpty()
    }

    fun invokeScript(node: XamlNode, scriptName: String, args: List<String> = emptyList()): String {
        if (!node.isScriptEnabled) {
            onDiagnosticNote("WebBrowser.InvokeScript('$scriptName') ignored because IsScriptEnabled=false")
            return ""
        }
        val evaluator = onEvaluateScript
        if (evaluator != null) {
            return evaluator(node.id, scriptName, args).orEmpty()
        }
        val jsCall = buildJsInvocation(scriptName, args)
        val st = stateFor(node)
        st.pendingScripts += jsCall
        node.browserCommandSeq++
        node.browserPendingCommand = "eval:$jsCall"
        return ""
    }

    /** Called by Android WebView when a link/redirect starts navigating. Returns true if guest cancelled it. */
    fun notifyHostNavigating(node: XamlNode, uri: String): Boolean {
        return onDispatchEvent?.invoke(node, "Navigating", node.navigatingHandlerName, uri, null, true) == true
    }

    /** Called by Android WebView when navigation commits. */
    fun notifyHostNavigated(node: XamlNode, uri: String, hostCanGoBack: Boolean, hostCanGoForward: Boolean) {
        val st = stateFor(node)
        st.isNavigating = false
        node.navigateUri = uri
        node.browserCanGoBack = hostCanGoBack || st.historyIndex > 0
        node.browserCanGoForward = hostCanGoForward || st.historyIndex < st.history.lastIndex
        dispatcher.beginInvoke {
            onDispatchEvent?.invoke(node, "Navigated", node.navigatedHandlerName, uri, null, false)
        }
    }

    /** Called by Android WebView when the document finishes loading. */
    fun notifyHostLoadCompleted(node: XamlNode, uri: String, htmlSnapshot: String? = null) {
        val st = stateFor(node)
        st.isNavigating = false
        if (!htmlSnapshot.isNullOrEmpty()) {
            st.savedHtml = htmlSnapshot
        }
        dispatcher.beginInvoke {
            onDispatchEvent?.invoke(node, "LoadCompleted", node.loadCompletedHandlerName, uri, null, false)
        }
    }

    /** Called by Android WebView when navigation fails. */
    fun notifyHostNavigationFailed(node: XamlNode, uri: String, errorDescription: String) {
        val st = stateFor(node)
        st.isNavigating = false
        onDiagnosticNote("WebBrowser.NavigationFailed($uri): $errorDescription")
        dispatcher.beginInvoke {
            onDispatchEvent?.invoke(node, "NavigationFailed", node.navigationFailedHandlerName, uri, errorDescription, false)
        }
    }

    /** Called by Android WebView when page JS invokes `window.external.notify(value)`. */
    fun notifyHostScriptNotify(node: XamlNode, value: String) {
        if (!node.isScriptEnabled) return
        dispatcher.beginInvoke {
            onDispatchEvent?.invoke(node, "ScriptNotify", node.scriptNotifyHandlerName, node.navigateUri, value, false)
        }
    }

    private fun syncHistoryFlags(node: XamlNode, st: BrowserState) {
        node.browserCanGoBack = st.historyIndex > 0
        node.browserCanGoForward = st.historyIndex < st.history.lastIndex
    }

    companion object {
        fun buildJsInvocation(scriptName: String, args: List<String>): String {
            if (scriptName == "eval" && args.size == 1) return args[0]
            val encodedArgs = args.joinToString(",") { a ->
                val escaped = a.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
                "\"$escaped\""
            }
            return "$scriptName($encodedArgs)"
        }

        private fun resolveWithBase(base: String, uri: String): String {
            val trimmed = uri.trim()
            if (trimmed.isEmpty() || trimmed.contains("://") || trimmed.startsWith("about:") || trimmed.startsWith("data:") || trimmed.startsWith("javascript:")) {
                return trimmed
            }
            if (base.isBlank()) return trimmed
            val cleanBase = base.trimEnd('/')
            val cleanRel = trimmed.trimStart('/')
            return "$cleanBase/$cleanRel"
        }
    }
}
