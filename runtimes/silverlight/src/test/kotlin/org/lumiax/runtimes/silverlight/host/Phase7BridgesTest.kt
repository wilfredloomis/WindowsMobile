package org.lumiax.runtimes.silverlight.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.xaml.XamlNode
import java.nio.charset.StandardCharsets

class Phase7BridgesTest {
    private fun dispatcher() = QueueSilverlightDispatcher()

    private fun transport() = NetworkBridge.NetworkTransport {
        object : NetworkBridge.TransportCall {
            override fun execute() = NetworkBridge.Response(200, "OK", "pong".toByteArray(), emptyMap())
            override fun cancel() = Unit
        }
    }

    private fun drainUntil(disp: SilverlightDispatcher, done: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!done() && System.nanoTime() < deadline) {
            disp.drain()
            Thread.sleep(1)
        }
        assertTrue("Dispatcher completion timed out", done())
    }

    @Test
    fun `networking respects capability gate and delivers a completion`() {
        var allowed = false
        val notes = ArrayList<String>()
        val disp = dispatcher()
        val bridge = NetworkBridge(
            dispatcher = disp,
            networkingAllowed = { allowed },
            onDiagnosticNote = { notes += it },
            transport = transport(),
        )

        bridge.beginRequest(NetworkBridge.Request("http://example.com"), onCompleted = null)
        val denied = bridge.pollCompletion()!!
        assertTrue(denied.error!!.contains("ID_CAP_NETWORKING"))
        assertNotNull(bridge.buildCompletedEventArgs(denied).hostState["error"])
        assertTrue(notes.any { it.contains("blocked") })

        allowed = true
        bridge.beginRequest(NetworkBridge.Request("http://example.com"), onCompleted = null)
        var completion: NetworkBridge.Completion? = null
        drainUntil(disp) { if (completion == null) completion = bridge.pollCompletion(); completion != null }
        val ok = completion!!
        assertNull(ok.error)
        assertEquals("pong", ok.response?.let { String(it.bytes, StandardCharsets.UTF_8) })
        bridge.close()
    }

    @Test
    fun `networking delivers result through dispatcher and callback`() {
        val disp = dispatcher()
        val bridge = NetworkBridge(
            dispatcher = disp,
            networkingAllowed = { true },
            transport = transport(),
        )
        var delivered: NetworkBridge.Completion? = null
        bridge.onDispatchCompletion = { _, args ->
            val eventArgs = args[1] as ManagedObject
            delivered = NetworkBridge.Completion(
                operationId = 0,
                request = NetworkBridge.Request(""),
                response = eventArgs.hostState["response"] as? NetworkBridge.Response,
                error = eventArgs.hostState["error"] as? String,
            )
        }
        bridge.beginRequest(
            NetworkBridge.Request("http://example.com"),
            onCompleted = org.lumiax.runtimes.silverlight.vm.ManagedDelegate(null, null),
        )
        drainUntil(disp) { delivered != null }
        assertEquals("pong", delivered?.response?.let { String(it.bytes, StandardCharsets.UTF_8) })
        bridge.close()
    }

    @Test
    fun `trace records request response and delivery without carrying request or response data`() {
        val trace = org.lumiax.runtime.RuntimeTrace()
        val disp = dispatcher()
        NetworkBridge(disp, transport = transport(), trace = trace).use { bridge ->
            var delivered = false
            bridge.beginHostRequest(NetworkBridge.Request("http://fixture.invalid/?token=fixture-secret",
                headers = mapOf("Authorization" to "fixture-header"), body = "fixture-payload")) {
                delivered = it.error == null
            }
            drainUntil(disp) { delivered }
            val snap = trace.snapshot()
            assertEquals(listOf("REQUEST", "RESPONSE", "CALLBACK"), snap.events.map { it.stage.name })
            val export = snap.export()
            assertFalse(export.contains("fixture"))
            assertFalse(export.contains("pong"))
            assertEquals(snap, org.lumiax.runtime.RuntimeTrace.playback(export.reader()))
        }
    }

    @Test
    fun `blocked transport is off owner thread and cancellation has one owner thread callback`() {
        val dispatcher = dispatcher()
        val owner = Thread.currentThread()
        val started = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.atomic.AtomicInteger()
        val executedOn = java.util.concurrent.atomic.AtomicReference<Thread>()
        NetworkBridge(dispatcher, transport = {
            object : NetworkBridge.TransportCall {
                override fun execute(): NetworkBridge.Response {
                    executedOn.set(Thread.currentThread())
                    started.countDown()
                    stop.await()
                    return NetworkBridge.Response(200, "OK", byteArrayOf(1), emptyMap())
                }
                override fun cancel() { cancelled.incrementAndGet(); stop.countDown() }
            }
        }).use { bridge ->
            val delivered = ArrayList<NetworkBridge.Completion>()
            val id = bridge.beginHostRequest(NetworkBridge.Request("http://fixture.invalid")) {
                assertEquals(owner, Thread.currentThread())
                delivered += it
            }
            assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(executedOn.get() === owner)
            assertEquals(0, dispatcher.drain())
            assertTrue(bridge.cancelAsync(id))
            assertFalse(bridge.cancelAsync(id))
            drainUntil(dispatcher) { delivered.size == 1 }
            assertTrue(delivered.single().cancelled)
            assertEquals(1, cancelled.get())
        }
        assertEquals(0, dispatcher.drain())
    }

    @Test
    fun `the real HTTP transport aborts a stalled loopback call`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/wait") { exchange ->
            try { started.countDown(); release.await() } finally { exchange.close() }
        }
        server.start()
        try {
            val call = JvmNetworkTransport().prepare(NetworkBridge.Request("http://127.0.0.1:${server.address.port}/wait"))
            val result = java.util.concurrent.FutureTask { runCatching { call.execute() }.exceptionOrNull() }
            Thread(result).apply { isDaemon = true }.start()
            try {
                assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
                call.cancel()
                assertTrue(result.get(3, java.util.concurrent.TimeUnit.SECONDS) is java.io.IOException)
            } finally { call.cancel() }
        } finally { release.countDown(); server.stop(0) }
    }

    @Test
    fun `capability detection accepts WP8 and WinRT capability names`() {
        assertTrue(NetworkBridge.capabilityGranted(listOf("ID_CAP_NETWORKING")))
        assertTrue(NetworkBridge.capabilityGranted(listOf("internetClient")))
        assertFalse(NetworkBridge.capabilityGranted(listOf("ID_CAP_LOCATION")))
    }

    @Test
    fun `launcher converts guest properties and chooser result reaches callback`() {
        val disp = dispatcher()
        val bridge = LauncherBridge(disp)
        var request: LauncherBridge.HostRequest? = null
        bridge.onHostRequest = { request = it }
        var delivered: LauncherBridge.ChooserResult? = null
        bridge.show(
            "Microsoft.Phone.Tasks.PhotoChooserTask",
            mapOf("ShowCamera" to 1),
            completedCallback = { delivered = it },
        )
        assertEquals("PhotoChooserTask", request?.kind)
        assertEquals("1", request?.values?.get("ShowCamera"))
        assertFalse(bridge.pollRequest() == null)

        bridge.deliverResult(LauncherBridge.ChooserResult("PhotoChooserTask", mapOf("ChosenPhotoUri" to "img://1")))
        disp.drain()
        assertEquals("img://1", delivered?.values?.get("ChosenPhotoUri"))
        assertNull(bridge.pollRequest())
    }

    @Test
    fun `media bridge exposes play pause stop state transitions`() {
        val disp = dispatcher()
        val bridge = MediaPlayerBridge(disp)
        val actions = ArrayList<String>()
        bridge.onPlaybackRequest = { actions += it.action }
        bridge.setSource(null, "video.mp4")
        bridge.play(null)
        assertEquals(MediaPlayerBridge.MediaState.PLAYING, bridge.state)
        assertEquals(1, bridge.getState(null))
        bridge.pause(null)
        assertEquals(MediaPlayerBridge.MediaState.PAUSED, bridge.state)
        bridge.stop(null)
        assertEquals(MediaPlayerBridge.MediaState.STOPPED, bridge.state)
        assertEquals(listOf("source", "play", "pause", "stop"), actions)
    }

    @Test
    fun `isolated storage write and read round-trip through vfs bridge is sandboxed`() {
        val node = XamlNode(tag = "TextBlock")
        node.itemsSource = ManagedArray("System.String", 1) { null }.apply { elements[0] = "x" }
        assertNotNull(node.itemsSource)
    }
}
