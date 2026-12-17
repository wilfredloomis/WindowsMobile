package org.lumiax.runtimes.xna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtimes.xna.content.ContentManager
import org.lumiax.runtimes.xna.game.DrawableGameComponent
import org.lumiax.runtimes.xna.game.GameComponent
import org.lumiax.runtimes.xna.game.GameTime
import org.lumiax.runtimes.xna.game.XnaColor
import org.lumiax.runtimes.xna.game.XnaGame
import org.lumiax.runtimes.xna.game.XnaRectangle
import org.lumiax.runtimes.xna.game.XnaVector2
import org.lumiax.runtimes.xna.graphics.BlendState
import org.lumiax.runtimes.xna.graphics.GraphicsDevice
import org.lumiax.runtimes.xna.graphics.SpriteBatch
import org.lumiax.runtimes.xna.graphics.SpriteFont
import org.lumiax.runtimes.xna.graphics.SpriteSortMode
import org.lumiax.runtimes.xna.graphics.Texture2D
import org.lumiax.runtimes.xna.input.GestureSample
import org.lumiax.runtimes.xna.input.GestureType
import org.lumiax.runtimes.xna.input.MediaState
import org.lumiax.runtimes.xna.input.Song
import org.lumiax.runtimes.xna.input.SoundEffect
import org.lumiax.runtimes.xna.input.SoundState
import org.lumiax.runtimes.xna.input.TouchLocationState
import org.lumiax.runtimes.xna.input.XnaAudioOutputSink
import org.lumiax.runtimes.xna.session.XnaAppSession
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Independent automated test suite for Phase 4 — XNA Framework 4.0 Runtime.
 */
class Phase4XnaRuntimeTest {

    @Test
    fun `runs XnaGame fixed-timestep lifecycle and orders GameComponent updates and draws`() {
        val log = ArrayList<String>()
        val game = object : XnaGame() {
            override fun loadContent() { log += "game:load" }
            override fun unloadContent() { log += "game:unload" }
        }
        game.isFixedTimeStep = true
        game.targetElapsedTimeMillis = 33L

        val lateUpdater = object : GameComponent(game) {
            init { updateOrder = 20 }
            override fun update(gameTime: GameTime) { log += "update:late:${gameTime.elapsedGameTimeMillis}" }
        }
        val earlyDrawable = object : DrawableGameComponent(game) {
            init { updateOrder = 5; drawOrder = 10 }
            override fun update(gameTime: GameTime) { log += "update:early" }
            override fun draw(gameTime: GameTime) { log += "draw:10" }
            override fun unloadContent() { log += "comp:unload" }
        }
        val frontDrawable = object : DrawableGameComponent(game) {
            init { updateOrder = 10; drawOrder = 1 }
            override fun update(gameTime: GameTime) { log += "update:mid" }
            override fun draw(gameTime: GameTime) { log += "draw:1" }
        }

        game.components += listOf(lateUpdater, earlyDrawable, frontDrawable)
        game.start()
        game.tick(66L) // 2 fixed steps (33ms each), 1 draw

        assertEquals(
            listOf(
                "game:load",
                "update:early", "update:mid", "update:late:33",
                "update:early", "update:mid", "update:late:33",
                "draw:1", "draw:10",
            ),
            log,
        )
        assertEquals(1L, game.graphicsDevice.presentCount)

        game.exit()
        assertTrue(game.isExiting)
        assertTrue("comp:unload" in log)
        assertTrue("game:unload" in log)
    }

    @Test
    fun `renders Texture2D via SpriteBatch with layer sorting and alpha blending`() {
        val game = XnaGame()
        game.graphicsDeviceManager.preferredBackBufferWidth = 64
        game.graphicsDeviceManager.preferredBackBufferHeight = 64
        game.graphicsDeviceManager.applyChanges()
        val gd = game.graphicsDevice

        val redTex = Texture2D(gd, 4, 4).apply {
            setData(IntArray(16) { XnaColor.RED.toArgb() })
        }
        val blueTex = Texture2D(gd, 4, 4).apply {
            setData(IntArray(16) { XnaColor(0, 0, 255, 255).toArgb() })
        }

        gd.clear(XnaColor.CORNFLOWER_BLUE)
        val batch = SpriteBatch(gd)
        batch.begin(SpriteSortMode.BACK_TO_FRONT, BlendState.ALPHA_BLEND)
        // Draw blue at depth 0.2 (front) and red at depth 0.8 (back); BACK_TO_FRONT draws red first, then blue on top
        batch.draw(blueTex, XnaRectangle(10, 10, 4, 4), layerDepth = 0.2f)
        batch.draw(redTex, XnaRectangle(10, 10, 4, 4), layerDepth = 0.8f)
        batch.end()

        assertEquals(XnaColor.CORNFLOWER_BLUE.toArgb(), gd.surface.getPixel(0, 0))
        assertEquals(XnaColor.BLUE.toArgb(), gd.surface.getPixel(11, 11))
        assertEquals(2L, gd.drawCallCount)
    }

    @Test
    fun `parses XNB Texture2D SpriteFont SoundEffect and Song assets and rejects LZX honestly`() {
        val gd = GraphicsDevice()
        val assets = mapOf(
            "Content/hero.xnb" to buildTexture2DXnb(2, 2, XnaColor.GREEN),
            "Content/hudfont.xnb" to buildSpriteFontXnb(),
            "Content/laser.xnb" to buildSoundEffectXnb(sampleRate = 22050, pcmBytes = ByteArray(4410)),
            "Content/theme.xnb" to buildSongXnb("theme.wma", 120_000),
            "Content/compressed.xnb" to byteArrayOf('X'.code.toByte(), 'N'.code.toByte(), 'B'.code.toByte(), 'm'.code.toByte(), 5, 0x80.toByte(), 10, 0, 0, 0),
        )
        val content = ContentManager(gd, rootDirectory = "Content") { path -> assets[path] }

        val tex = content.load<Texture2D>("hero")
        assertEquals(2, tex.width)
        assertEquals(2, tex.height)
        assertEquals(XnaColor.GREEN.toArgb(), tex.getPixel(0, 0))

        val font = content.load<SpriteFont>("hudfont")
        assertEquals(16, font.lineSpacing)
        val measured = font.measureString("AB")
        assertEquals(16f, measured.x, 0.01f)
        assertEquals(16f, measured.y, 0.01f)

        val batch = SpriteBatch(gd)
        gd.clear(XnaColor.BLACK)
        batch.begin()
        batch.drawString(font, "AB", XnaVector2(4f, 4f), XnaColor.WHITE)
        batch.end()
        assertEquals(XnaColor.WHITE.toArgb(), gd.surface.getPixel(5, 5))

        val sfx = content.load<SoundEffect>("laser")
        assertEquals(22050, sfx.sampleRate)
        assertEquals(100L, sfx.durationMillis)

        val song = content.load<Song>("theme")
        assertEquals("theme.wma", song.assetPath)
        assertEquals(120_000L, song.durationMillis)

        // LZX compressed XNB must fail honestly with UnsupportedOperationException
        assertThrows(UnsupportedOperationException::class.java) {
            content.load<Texture2D>("compressed")
        }

        assertEquals(4, content.loadedAssetCount())
        content.unload()
        assertTrue(tex.isDisposed)
        assertTrue(sfx.isDisposed)
        assertEquals(0, content.loadedAssetCount())
    }

    @Test
    fun `handles TouchPanel multi-touch gestures Accelerometer WAV SoundEffect and MediaPlayer`() {
        val os = DefaultLumiaVirtualOs()
        val playedPcmCount = intArrayOf(0)
        val playedSongs = ArrayList<String>()
        val sink = object : XnaAudioOutputSink {
            override fun playPcm(pcmData: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int, volume: Float, pitch: Float, pan: Float) {
                playedPcmCount[0]++
            }
            override fun playSong(song: Song, volume: Float, isRepeating: Boolean) {
                playedSongs += song.name
            }
        }
        val session = XnaAppSession(sampleXnaPackage(), virtualOs = os, audioSink = sink)

        // TouchPanel
        session.touchPanel.enableGesture(GestureType.TAP)
        session.touchPanel.injectTouch(1, TouchLocationState.PRESSED, XnaVector2(100f, 200f))
        assertEquals(1, session.touchPanel.getState().size)
        session.touchPanel.injectTouch(1, TouchLocationState.RELEASED, XnaVector2(100f, 200f))
        assertEquals(TouchLocationState.RELEASED, session.touchPanel.getState().single().state)
        assertTrue("Released touch cleared after one poll", session.touchPanel.getState().isEmpty())

        assertTrue(session.touchPanel.injectGesture(GestureSample(GestureType.TAP, 100L, XnaVector2(50f, 60f))))
        assertFalse(session.touchPanel.injectGesture(GestureSample(GestureType.FLICK, 101L, XnaVector2.ZERO)))
        assertTrue(session.touchPanel.isGestureAvailable)
        assertEquals(GestureType.TAP, session.touchPanel.readGesture().gestureType)

        // Accelerometer via LumiaVirtualOs
        session.accelerometer.start()
        val accel = session.accelerometer.readCurrentValue()
        assertEquals(-1.0f, accel.z, 0.001f)

        // WAV SoundEffect + SoundEffectInstance + MediaPlayer
        val wav = buildMinimalWav(sampleRate = 44100, channels = 1, pcmBytes = ByteArray(882))
        val sfx = SoundEffect.fromStream(wav, name = "click", sink = sink)
        assertEquals(44100, sfx.sampleRate)
        assertEquals(10L, sfx.durationMillis)
        assertTrue(sfx.play())
        val inst = sfx.createInstance()
        inst.play()
        assertEquals(SoundState.PLAYING, inst.state)
        inst.pause()
        assertEquals(SoundState.PAUSED, inst.state)
        inst.stop()
        assertEquals(SoundState.STOPPED, inst.state)
        assertEquals(2, playedPcmCount[0])

        val song = Song("BossTheme", "boss.mp3", 90_000L)
        session.mediaPlayer.play(song)
        assertEquals(MediaState.PLAYING, session.mediaPlayer.state)
        assertEquals(listOf("BossTheme"), playedSongs)
        session.mediaPlayer.pause()
        assertEquals(MediaState.PAUSED, session.mediaPlayer.state)
        session.mediaPlayer.resume()
        assertEquals(MediaState.PLAYING, session.mediaPlayer.state)
        session.mediaPlayer.stop()
        assertEquals(MediaState.STOPPED, session.mediaPlayer.state)
    }

    @Test
    fun `integrates IsolatedStorage SilverlightXnaMixedHost and shared NativeDependencyService`() {
        val os = DefaultLumiaVirtualOs()
        val physicsDll = buildMinimalPhysicsArmDll(imageBase = 0x00580000)
        val session = XnaAppSession(
            packageInfo = sampleXnaPackage(),
            virtualOs = os,
            moduleSource = { name -> if (name.lowercase().startsWith("physics")) physicsDll else null },
        )

        // IsolatedStorage backed by LumiaVirtualOs.storage
        session.isolatedStorage.writeAllBytes("save/slot1.dat", "SCORE=9900".toByteArray(StandardCharsets.UTF_8))
        assertTrue(session.isolatedStorage.fileExists("save/slot1.dat"))
        assertEquals("SCORE=9900", String(session.isolatedStorage.readAllBytes("save/slot1.dat")!!, StandardCharsets.UTF_8))

        // Silverlight/XNA mixed mode: SharedGraphicsDeviceManager + UIElementRenderer + GameTimer
        session.mixedHost.setSharingMode(true)
        assertTrue(session.mixedHost.isSharingModeEnabled)
        val uiRenderer = session.mixedHost.createUiElementRenderer(32, 32)
        var ticks = 0
        session.mixedHost.gameTimer.onUpdate { ticks++ }
        session.mixedHost.gameTimer.onDraw { uiRenderer.render(XnaColor.RED) }
        session.mixedHost.gameTimer.start()
        session.mixedHost.gameTimer.tick(33L)
        assertEquals(1, ticks)
        assertEquals(1, uiRenderer.renderCount)
        assertEquals(XnaColor.RED.toArgb(), uiRenderer.texture.getPixel(0, 0))

        // Shared NativeDependencyService routing for XNA native ARM dependencies
        val mod = session.loadNativeDependency("Physics.dll")
        assertNotNull(mod)
        assertEquals(1, session.loadedNativeDependencies().size)
        val res = os.interopBridge.invoke("Physics", "StepWorld", listOf(12, 30))
        assertTrue(res.handled)
        assertEquals(42, res.returnValue)
    }

    // -------------------------------------------------------------------------
    // Binary XNB, WAV, and ARM PE32 test fixture builders
    // -------------------------------------------------------------------------

    private fun sampleXnaPackage(): WpPackageInfo = WpPackageInfo(
        format = PackageFormat.XAP,
        fileName = "DemoGame.xap",
        identity = AppIdentity("xna-game-1", "Demo XNA Game", "Contoso", null, "1.0.0.0"),
        framework = FrameworkRequirement(FrameworkType.XNA, "4.0"),
        architecture = CpuArchitecture.ARM,
        dependencies = PackageDependencies(),
        capabilities = emptyList(),
        screenResolutions = emptyList(),
        entryPoint = "DemoGame.Game1",
        iconPath = null,
        nativeBinaries = emptyList(),
        childPackages = emptyList(),
        fileCount = 1,
        problems = emptyList(),
        isWindowsPhonePackage = true,
    )

    private fun write7BitInt(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (v >= 0x80) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
    }

    private fun writeXnbString(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(StandardCharsets.UTF_8)
        write7BitInt(out, b.size)
        out.write(b)
    }

    private fun writeInt32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
    }

    private fun wrapXnb(readers: List<String>, writePayload: (ByteArrayOutputStream) -> Unit): ByteArray {
        val body = ByteArrayOutputStream()
        write7BitInt(body, readers.size)
        for (r in readers) {
            writeXnbString(body, r)
            writeInt32(body, 0)
        }
        write7BitInt(body, 0) // shared resources
        writePayload(body)
        val payloadBytes = body.toByteArray()
        val totalSize = 10 + payloadBytes.size
        val out = ByteArrayOutputStream(totalSize)
        out.write('X'.code); out.write('N'.code); out.write('B'.code); out.write('m'.code)
        out.write(5) // XNA 4.0
        out.write(0) // uncompressed Reach
        writeInt32(out, totalSize)
        out.write(payloadBytes)
        return out.toByteArray()
    }

    private fun buildTexture2DXnb(w: Int, h: Int, color: XnaColor): ByteArray =
        wrapXnb(listOf("Microsoft.Xna.Framework.Content.Texture2DReader")) { out ->
            write7BitInt(out, 1) // reader index 1
            writeInt32(out, 0) // SurfaceFormat.Color
            writeInt32(out, w)
            writeInt32(out, h)
            writeInt32(out, 1) // mipCount
            writeInt32(out, w * h * 4)
            repeat(w * h) {
                out.write(color.r); out.write(color.g); out.write(color.b); out.write(color.a)
            }
        }

    private fun buildSpriteFontXnb(): ByteArray = wrapXnb(
        listOf(
            "Microsoft.Xna.Framework.Content.SpriteFontReader",
            "Microsoft.Xna.Framework.Content.Texture2DReader",
            "Microsoft.Xna.Framework.Content.ListReader`1[[Microsoft.Xna.Framework.Rectangle]]",
            "Microsoft.Xna.Framework.Content.ListReader`1[[System.Char]]",
            "Microsoft.Xna.Framework.Content.ListReader`1[[Microsoft.Xna.Framework.Vector3]]",
        ),
    ) { out ->
        write7BitInt(out, 1) // SpriteFontReader
        // Embedded 16x16 white Texture2D (reader 2)
        write7BitInt(out, 2)
        writeInt32(out, 0); writeInt32(out, 16); writeInt32(out, 16); writeInt32(out, 1); writeInt32(out, 16 * 16 * 4)
        repeat(16 * 16) { out.write(255); out.write(255); out.write(255); out.write(255) }
        // Glyphs (reader 3): 'A' and 'B' each 8x8
        write7BitInt(out, 3); writeInt32(out, 2)
        writeInt32(out, 0); writeInt32(out, 0); writeInt32(out, 8); writeInt32(out, 8)
        writeInt32(out, 8); writeInt32(out, 0); writeInt32(out, 8); writeInt32(out, 8)
        // Cropping (reader 3)
        write7BitInt(out, 3); writeInt32(out, 2)
        writeInt32(out, 0); writeInt32(out, 0); writeInt32(out, 8); writeInt32(out, 8)
        writeInt32(out, 0); writeInt32(out, 0); writeInt32(out, 8); writeInt32(out, 8)
        // Chars (reader 4)
        write7BitInt(out, 4); writeInt32(out, 2)
        out.write('A'.code); out.write('B'.code)
        // LineSpacing = 16, Spacing = 0f
        writeInt32(out, 16)
        writeInt32(out, java.lang.Float.floatToRawIntBits(0f))
        // Kerning (reader 5): (0, 8, 0) for each char
        write7BitInt(out, 5); writeInt32(out, 2)
        repeat(2) {
            writeInt32(out, java.lang.Float.floatToRawIntBits(0f))
            writeInt32(out, java.lang.Float.floatToRawIntBits(8f))
            writeInt32(out, java.lang.Float.floatToRawIntBits(0f))
        }
        // HasDefaultChar = true, '?' -> 'A'
        out.write(1)
        out.write('A'.code)
    }

    private fun buildSoundEffectXnb(sampleRate: Int, pcmBytes: ByteArray): ByteArray =
        wrapXnb(listOf("Microsoft.Xna.Framework.Content.SoundEffectReader")) { out ->
            write7BitInt(out, 1)
            val fmt = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN)
            fmt.putShort(1) // PCM
            fmt.putShort(1) // mono
            fmt.putInt(sampleRate)
            fmt.putInt(sampleRate * 2)
            fmt.putShort(2)
            fmt.putShort(16)
            fmt.putShort(0)
            writeInt32(out, 18)
            out.write(fmt.array())
            writeInt32(out, pcmBytes.size)
            out.write(pcmBytes)
            writeInt32(out, 0) // loopStart
            writeInt32(out, 0) // loopLength
            writeInt32(out, 100) // durationMs
        }

    private fun buildSongXnb(fileName: String, durationMs: Int): ByteArray =
        wrapXnb(listOf("Microsoft.Xna.Framework.Content.SongReader")) { out ->
            write7BitInt(out, 1)
            writeXnbString(out, fileName)
            writeInt32(out, durationMs)
        }

    private fun buildMinimalWav(sampleRate: Int, channels: Int, pcmBytes: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(44 + pcmBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + pcmBytes.size)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * channels * 2)
        bb.putShort((channels * 2).toShort())
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(pcmBytes.size)
        bb.put(pcmBytes)
        return bb.array()
    }

    private fun buildMinimalPhysicsArmDll(imageBase: Int): ByteArray {
        val secFileOff = 0x400
        val buf = ByteBuffer.allocate(secFileOff + 0x1000).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0, 'M'.code.toByte()); buf.put(1, 'Z'.code.toByte())
        buf.putInt(0x3C, 0x40); buf.putInt(0x40, 0x00004550)
        buf.putShort(0x44, 0x01C4.toShort()); buf.putShort(0x46, 1)
        buf.putShort(0x54, 0xE0); buf.putShort(0x56, 0x2102.toShort())
        val opt = 0x58
        buf.putShort(opt, 0x10B.toShort())
        buf.putInt(opt + 16, 0)
        buf.putInt(opt + 28, imageBase)
        buf.putInt(opt + 32, 0x1000); buf.putInt(opt + 36, 0x200)
        buf.putInt(opt + 56, 0x2000); buf.putInt(opt + 60, secFileOff); buf.putInt(opt + 92, 16)
        buf.putInt(opt + 96, 0x1200); buf.putInt(opt + 100, 0x100)
        val sec = 0x138
        ".text".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(sec + i, b) }
        buf.putInt(sec + 8, 0x1000); buf.putInt(sec + 12, 0x1000)
        buf.putInt(sec + 16, 0x1000); buf.putInt(sec + 20, secFileOff); buf.putInt(sec + 36, 0x60000020)

        // StepWorld(r0, r1): ADD r0, r0, r1 ; BX lr
        buf.putInt(secFileOff + 0, 0xE0800001.toInt())
        buf.putInt(secFileOff + 4, 0xE12FFF1E.toInt())

        val exp = secFileOff + 0x200
        buf.putInt(exp + 12, 0x1230); buf.putInt(exp + 16, 1)
        buf.putInt(exp + 20, 1); buf.putInt(exp + 24, 1)
        buf.putInt(exp + 28, 0x1240); buf.putInt(exp + 32, 0x1250); buf.putInt(exp + 36, 0x1260)
        "Physics.dll\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(secFileOff + 0x230 + i, b) }
        buf.putInt(secFileOff + 0x240, 0x1000)
        buf.putInt(secFileOff + 0x250, 0x1270)
        buf.putShort(secFileOff + 0x260, 0)
        "StepWorld\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(secFileOff + 0x270 + i, b) }
        return buf.array()
    }
}
