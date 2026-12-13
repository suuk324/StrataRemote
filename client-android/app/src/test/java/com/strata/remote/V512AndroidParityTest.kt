package com.strata.remote

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun decodeBinaryInputBatch(data: ByteArray): List<BinaryInputItem> {
    if (data.isEmpty()) return emptyList()
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val count = buf.get().toInt() and 0xFF
    val items = ArrayList<BinaryInputItem>(count)
    repeat(count) {
        when (buf.get().toInt() and 0xFF) {
            1 -> {
                val x = buf.short.toInt() and 0xFFFF
                val y = buf.short.toInt() and 0xFFFF
                items.add(BinaryInputItem.MouseMoveAbs(x, y))
            }
            2 -> {
                val dx = buf.short.toInt()
                val dy = buf.short.toInt()
                items.add(BinaryInputItem.MouseMoveRel(dx, dy))
            }
            3 -> {
                val btn = buf.get().toInt() and 0xFF
                val down = buf.get().toInt() != 0
                items.add(BinaryInputItem.MouseButton(btn, down))
            }
            4 -> {
                val dx = buf.short.toInt()
                val dy = buf.short.toInt()
                items.add(BinaryInputItem.MouseWheel(dx, dy))
            }
            5 -> {
                val vk = buf.short.toInt() and 0xFFFF
                val scan = buf.short.toInt() and 0xFFFF
                val down = buf.get().toInt() != 0
                val ext = buf.get().toInt() != 0
                items.add(BinaryInputItem.Key(vk, scan, down, ext))
            }
            6 -> {
                val buttons = buf.short.toInt() and 0xFFFF
                val lt = buf.get().toInt() and 0xFF
                val rt = buf.get().toInt() and 0xFF
                val lx = buf.short.toInt()
                val ly = buf.short.toInt()
                val rx = buf.short.toInt()
                val ry = buf.short.toInt()
                items.add(BinaryInputItem.GamepadState(buttons, lt, rt, lx, ly, rx, ry))
            }
            7 -> {
                val len = buf.short.toInt() and 0xFFFF
                val raw = ByteArray(len)
                buf.get(raw)
                items.add(BinaryInputItem.UnicodeText(String(raw, Charsets.UTF_8)))
            }
            8 -> {
                val flags = buf.get().toInt() and 0xFF
                items.add(BinaryInputItem.LockStateSync((flags and 1) != 0, (flags and 2) != 0))
            }
            9 -> {
                val id = buf.int.toLong() and 0xFFFFFFFFL
                val phase = buf.get().toInt() and 0xFF
                val x = buf.short.toInt() and 0xFFFF
                val y = buf.short.toInt() and 0xFFFF
                items.add(BinaryInputItem.TouchContact(id, phase, x, y))
            }
            10 -> {
                val phase = buf.get().toInt() and 0xFF
                val x = buf.short.toInt() and 0xFFFF
                val y = buf.short.toInt() and 0xFFFF
                val pressure = buf.short.toInt() and 0xFFFF
                val tx = buf.get().toInt()
                val ty = buf.get().toInt()
                val buttons = buf.get().toInt() and 0xFF
                items.add(BinaryInputItem.PenContact(phase, x, y, pressure, tx, ty, buttons))
            }
        }
    }
    return items
}

class V512AndroidParityTest {

    @Test
    fun tabletMultiNeverSendsDownReliablyAndUsesMonotonicNativeTouchIds() {
        val binaryPackets = mutableListOf<ByteArray>()
        val reliableBatches = mutableListOf<List<BinaryInputItem>>()
        val controller = TouchAndPeripheralController(
            sendBinaryInput = { binaryPackets += it },
            onToggleKeyboard = {},
            onToggleControlCenter = {},
            onTransformChanged = { _, _, _ -> },
            sendReliableInput = { reliableBatches += it },
        ).apply {
            touchMode = TouchControlMode.TABLET_MULTI
            canControl = true
            viewWidth = 1000f
            viewHeight = 1000f
            videoWidth = 1000
            videoHeight = 1000
        }

        // First tap: Android pointerId = 0 -> monotonic native ID 1
        assertTrue(
            controller.handleMultiTouchTabletStep(
                MotionEvent.ACTION_DOWN,
                0,
                listOf(TouchPointerPoint(0, 300f, 300f)),
            ),
        )
        assertTrue(reliableBatches.isEmpty())
        val down1 = decodeBinaryInputBatch(binaryPackets.last()).filterIsInstance<BinaryInputItem.TouchContact>()
        assertEquals(1, down1.size)
        assertEquals(1L, down1[0].id)
        assertEquals(TouchPhase.DOWN, down1[0].phase)

        assertTrue(
            controller.handleMultiTouchTabletStep(
                MotionEvent.ACTION_UP,
                0,
                listOf(TouchPointerPoint(0, 300f, 300f)),
            ),
        )
        assertEquals(1, reliableBatches.size)
        assertTrue(reliableBatches.last().all { it is BinaryInputItem.TouchContact && it.phase == TouchPhase.UP })
        assertEquals(1L, (reliableBatches.last()[0] as BinaryInputItem.TouchContact).id)

        // Second tap reusing same Android pointerId = 0 -> monotonic native ID 2 (delayed UP for id=1 cannot cancel id=2)
        assertTrue(
            controller.handleMultiTouchTabletStep(
                MotionEvent.ACTION_DOWN,
                0,
                listOf(TouchPointerPoint(0, 310f, 310f)),
            ),
        )
        // Still only the release from tap #1 in reliableBatches!
        assertEquals(1, reliableBatches.size)
        val down2 = decodeBinaryInputBatch(binaryPackets.last()).filterIsInstance<BinaryInputItem.TouchContact>()
        assertEquals(2L, down2[0].id)
        assertEquals(TouchPhase.DOWN, down2[0].phase)
    }

    @Test
    fun directTouchTapAndDragStartNeverDuplicateOverReliableStream() {
        val binaryPackets = mutableListOf<ByteArray>()
        val reliableBatches = mutableListOf<List<BinaryInputItem>>()
        val controller = TouchAndPeripheralController(
            sendBinaryInput = { binaryPackets += it },
            onToggleKeyboard = {},
            onToggleControlCenter = {},
            onTransformChanged = { _, _, _ -> },
            sendReliableInput = { reliableBatches += it },
        ).apply {
            touchMode = TouchControlMode.DIRECT_TOUCH
            canControl = true
            viewWidth = 1920f
            viewHeight = 1080f
            videoWidth = 1920
            videoHeight = 1080
        }

        // Single quick tap -> emitted ONLY via UDP (binaryPackets), NEVER reliableBatches
        controller.handleDirectTouchStep(MotionEvent.ACTION_DOWN, 0, listOf(TouchPointerPoint(0, 500f, 500f)), 100L)
        controller.handleDirectTouchStep(MotionEvent.ACTION_UP, 0, listOf(TouchPointerPoint(0, 502f, 502f)), 130L)
        assertEquals(0, reliableBatches.size)
        assertEquals(1, binaryPackets.size)
        val tapItems = decodeBinaryInputBatch(binaryPackets.last())
        assertEquals(3, tapItems.size)
        assertTrue(tapItems[1] is BinaryInputItem.MouseButton && (tapItems[1] as BinaryInputItem.MouseButton).down)
        assertTrue(tapItems[2] is BinaryInputItem.MouseButton && !(tapItems[2] as BinaryInputItem.MouseButton).down)

        // Drag sequence: DOWN -> MOVE (>10px) -> UP -> only release LEFT=false enters reliableBatches
        binaryPackets.clear()
        controller.handleDirectTouchStep(MotionEvent.ACTION_DOWN, 0, listOf(TouchPointerPoint(1, 500f, 500f)), 200L)
        controller.handleDirectTouchStep(MotionEvent.ACTION_MOVE, 0, listOf(TouchPointerPoint(1, 540f, 500f)), 220L)
        assertEquals(0, reliableBatches.size)
        val dragStart = decodeBinaryInputBatch(binaryPackets.last())
        assertTrue(dragStart.any { it is BinaryInputItem.MouseButton && it.button == MouseBtn.LEFT && it.down })

        controller.handleDirectTouchStep(MotionEvent.ACTION_UP, 0, listOf(TouchPointerPoint(1, 560f, 500f)), 260L)
        assertEquals(1, reliableBatches.size)
        assertTrue(reliableBatches.single().all { it is BinaryInputItem.MouseButton && !it.down })
    }

    @Test
    fun blackBarTouchesReturnNullUnlessClampForDragAndAreIgnoredInDirectAndTablet() {
        // Landscape 1000x500 view with 1000x1000 square video in FIT -> rendered x in [250..750], y in [0..500]
        assertNull(
            TouchCoordinateMath.screenToNormalized(
                screenX = 100f,
                screenY = 250f,
                viewWidth = 1000f,
                viewHeight = 500f,
                videoWidth = 1000,
                videoHeight = 1000,
                aspectMode = AspectScaleMode.FIT,
                zoom = 1f,
                panX = 0f,
                panY = 0f,
                clampForDrag = false,
            ),
        )
        val clamped = TouchCoordinateMath.screenToNormalized(
            screenX = 100f,
            screenY = 250f,
            viewWidth = 1000f,
            viewHeight = 500f,
            videoWidth = 1000,
            videoHeight = 1000,
            aspectMode = AspectScaleMode.FIT,
            zoom = 1f,
            panX = 0f,
            panY = 0f,
            clampForDrag = true,
        )
        assertNotNull(clamped)
        assertEquals(0, clamped!!.first)

        // Direct touch DOWN inside left black bar -> tap produces zero packets
        val packets = mutableListOf<ByteArray>()
        val controller = TouchAndPeripheralController(
            sendBinaryInput = { packets += it },
            onToggleKeyboard = {},
            onToggleControlCenter = {},
            onTransformChanged = { _, _, _ -> },
        ).apply {
            touchMode = TouchControlMode.DIRECT_TOUCH
            aspectMode = AspectScaleMode.FIT
            canControl = true
            viewWidth = 1000f
            viewHeight = 500f
            videoWidth = 1000
            videoHeight = 1000
        }
        controller.handleDirectTouchStep(MotionEvent.ACTION_DOWN, 0, listOf(TouchPointerPoint(0, 50f, 250f)), 100L)
        controller.handleDirectTouchStep(MotionEvent.ACTION_UP, 0, listOf(TouchPointerPoint(0, 50f, 250f)), 130L)
        assertEquals(0, packets.size)

        // Tablet multi-touch DOWN inside black bar returns false & emits nothing
        controller.touchMode = TouchControlMode.TABLET_MULTI
        val accepted = controller.handleMultiTouchTabletStep(
            MotionEvent.ACTION_DOWN,
            0,
            listOf(TouchPointerPoint(0, 50f, 250f)),
        )
        assertTrue(!accepted)
        assertEquals(0, packets.size)
    }

    @Test
    fun keyboardAvoidanceShiftMathAndShiftedCoordinateRoundtripArePixelExact() {
        val viewH = 1000f
        val rect = RenderedVideoViewport.computeRenderedRect(
            viewW = 1000f,
            viewH = viewH,
            videoW = 1920,
            videoH = 1080,
            mode = AspectScaleMode.FIT,
            zoom = 1f,
            panX = 0f,
            panY = 0f,
            keyboardShiftPx = 0f,
        )
        // Anchor near bottom of desktop video (normY = 0.90) with 450px obstruction -> visibleBottom = 550
        val obstruction = KeyboardAvoidanceMath.computeTotalObstructionPx(
            imeHeightPx = 350f,
            shortcutAndPreviewBarHeightPx = 60f,
            extraPaddingPx = 40f,
        )
        assertEquals(450f, obstruction, 0.01f)
        val anchorNormY = 0.90f
        val unshiftedAnchorPx = rect[1] + (rect[3] - rect[1]) * anchorNormY
        val shiftPx = KeyboardAvoidanceMath.computeShiftPx(
            viewHeight = viewH,
            renderedRectPx = rect,
            currentShiftPx = 0f,
            anchorNormY = anchorNormY,
            totalObstructionPx = obstruction,
        )
        assertTrue(shiftPx > 0f)
        assertEquals(unshiftedAnchorPx - 550f, shiftPx, 0.5f)

        // Verify TouchCoordinateMath maps the shifted screen point back to the original desktop normY!
        val shiftedScreenY = unshiftedAnchorPx - shiftPx
        val mapped = TouchCoordinateMath.screenToNormalized(
            screenX = 500f,
            screenY = shiftedScreenY,
            viewWidth = 1000f,
            viewHeight = viewH,
            videoWidth = 1920,
            videoHeight = 1080,
            aspectMode = AspectScaleMode.FIT,
            zoom = 1f,
            panX = 0f,
            panY = 0f,
            keyboardShiftPx = shiftPx,
            clampForDrag = false,
        )
        assertNotNull(mapped)
        val expectedNorm = (anchorNormY * 65535f).toInt()
        assertTrue(kotlin.math.abs(mapped!!.second - expectedNorm) <= 2)
    }

    @Test
    fun pendingVideoFrameQueueCapTwoPreservesIdrAndDropsStalePFrame() {
        val queue = PendingVideoFrameQueue() // default maxCapacity must now be 2
        queue.enqueue(PendingVideoFrame(byteArrayOf(1), StrataProtocolConstants.VIDEO_FLAG_KEYFRAME, 2, 10L, 1920, 1080))
        queue.enqueue(PendingVideoFrame(byteArrayOf(2), 0, 2, 20L, 1920, 1080))
        queue.enqueue(PendingVideoFrame(byteArrayOf(3), 0, 2, 30L, 1920, 1080))
        assertEquals(2, queue.size())
        val first = queue.poll()!!
        val second = queue.poll()!!
        assertEquals(10L, first.ptsUs)
        assertEquals(30L, second.ptsUs)
    }

    @Test
    fun macValidatorAndQualityPresetsWorkAccurately() {
        assertEquals("AA:BB:CC:DD:EE:FF", MacAddressValidator.normalizeOrNull("aa-bb-cc-dd-ee-ff"))
        assertEquals("00:11:22:33:44:55", MacAddressValidator.normalizeOrNull("001122334455"))
        assertNull(MacAddressValidator.normalizeOrNull("not-a-mac"))
        assertEquals(1280 to 720, QualityPreset.FLUENT.width to QualityPreset.FLUENT.height)
        assertEquals(2560 to 1440, QualityPreset.BLURAY.width to QualityPreset.BLURAY.height)
    }

    @Test
    fun turnDualConfigIncludesCloudflareAndExplicitCustomCoturnPorts() {
        val custom = CustomTurnConfig(
            enabled = true,
            urls = listOf("turn.myvps.cn"),
            username = "u1",
            credential = "p1",
            udpPort = 13478,
            tcpPort = 13479,
            tlsPort = 8443,
        )
        val cf = CloudflareTurnConfig(
            enabled = true,
            host = "turn.cloudflare.com",
            username = "cfuser",
            credential = "cfpass",
        )
        val json = custom.toTurnJson(cf)!!
        val obj = org.json.JSONObject(json)
        assertEquals(13478, obj.getJSONObject("custom").getInt("udp_port"))
        assertEquals(13479, obj.getJSONObject("custom").getInt("tcp_port"))
        assertEquals(8443, obj.getJSONObject("custom").getInt("tls_port"))
        assertEquals("turn.cloudflare.com", obj.getJSONObject("cloudflare").getString("host"))
    }
}
