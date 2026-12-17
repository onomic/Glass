package app.glass.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class ControlPacketTest {

    @Test
    fun roundTripAllControlPacketTypesOverStream() {
        val packets = listOf(
            ControlPacket.Hello(role = PeerRole.SENDER, deviceName = "OnePlus Open"),
            ControlPacket.Hello(role = PeerRole.RECEIVER, deviceName = "Outback UIS7862"),
            ControlPacket.TouchEvent(TouchAction.DOWN, pointerId = 0, xNorm = 0.25f, yNorm = 0.75f, eventOffsetMs = 0),
            ControlPacket.TouchEvent(TouchAction.MOVE, pointerId = 0, xNorm = 0.50f, yNorm = 0.50f, eventOffsetMs = 16),
            ControlPacket.TouchEvent(TouchAction.UP, pointerId = 0, xNorm = 0.999f, yNorm = 0.001f, eventOffsetMs = 42),
            ControlPacket.TouchEvent(TouchAction.CANCEL, pointerId = 1, xNorm = 0f, yNorm = 1f, eventOffsetMs = 50),
            ControlPacket.NavCommand(NavAction.BACK),
            ControlPacket.NavCommand(NavAction.HOME),
            ControlPacket.NavCommand(NavAction.RECENTS),
            ControlPacket.MediaCommand(MediaAction.PLAY_PAUSE),
            ControlPacket.MediaCommand(MediaAction.NEXT),
            ControlPacket.MediaCommand(MediaAction.PREVIOUS),
            ControlPacket.TriggerAssistant,
            ControlPacket.LaunchApp(TargetPane.SECONDARY, "com.spotify.music"),
            ControlPacket.LaunchApp(TargetPane.HOME_PRIMARY, ""),
            ControlPacket.RequestKeyframe,
            QualityPreset.BALANCED.toSessionConfig(),
            ControlPacket.LayoutConfig(CarLayoutMode.SPLIT_60_40, viewportWidth = 768, viewportHeight = 820),
            ControlPacket.LayoutConfig(CarLayoutMode.STACK_60_40, viewportWidth = 768, viewportHeight = 740),
            ControlPacket.SwapPanes,
            ControlPacket.HeartbeatPing(timestampMs = 1_796_969_215_772L),
            ControlPacket.HeartbeatPong(echoedTimestampMs = 1_796_969_215_772L),
            ControlPacket.SenderStatus(
                streamState = StreamState.STREAMING,
                accessibilityEnabled = true,
                lastTouchInjectOk = true,
                audioStreaming = true,
            ),
            ControlPacket.SenderStatus(
                streamState = StreamState.IDLE,
                accessibilityEnabled = false,
                lastTouchInjectOk = false,
                audioStreaming = false,
            ),
            ControlPacket.MediaState(
                isPlaying = true,
                title = "Midnight City",
                artist = "M83",
                packageName = "com.spotify.music",
                appLabel = "Spotify",
                artworkBytes = byteArrayOf(1, 2, 3, 4, 5, 6),
            ),
            ControlPacket.DockApps(
                apps = listOf(
                    DockAppEntry("com.google.android.apps.maps", "Maps", byteArrayOf(9, 8, 7)),
                    DockAppEntry("com.spotify.music", "Spotify", byteArrayOf(4, 5)),
                ),
            ),
            ControlPacket.CarNotification(
                key = "0|com.google.android.apps.messaging|42|null|10234",
                packageName = "com.google.android.apps.messaging",
                appLabel = "Messages",
                title = "Sarah",
                text = "Are you picking up groceries on the way home?",
                timestampMs = 1_797_150_000_000L,
                canReply = true,
                isMessaging = true,
                smartReplies = listOf("On my way", "Driving — text soon", "Yes"),
                iconBytes = byteArrayOf(10, 20, 30, 40),
            ),
            ControlPacket.CarNotificationDismiss(
                key = "0|com.google.android.apps.messaging|42|null|10234",
            ),
            ControlPacket.NotificationAction(
                notificationKey = "0|com.google.android.apps.messaging|42|null|10234",
                action = NotificationActionType.REPLY,
                replyText = "On my way",
            ),
            ControlPacket.NotificationAction(
                notificationKey = "0|com.google.android.apps.messaging|42|null|10234",
                action = NotificationActionType.OPEN_IN_SPLIT,
            ),
            ControlPacket.NotificationAction(
                notificationKey = "0|com.google.android.apps.messaging|42|null|10234",
                action = NotificationActionType.DISMISS,
            ),
            ControlPacket.CancelAssistant,
            ControlPacket.VoiceSessionControl(
                mode = VoiceSessionMode.ASSISTANT,
                active = true,
            ),
            ControlPacket.VoiceSessionControl(
                mode = VoiceSessionMode.NOTIFICATION_REPLY,
                active = true,
                targetKey = "0|com.google.android.apps.messaging|42|null|10234",
            ),
            ControlPacket.VoiceSessionControl(
                mode = VoiceSessionMode.NOTIFICATION_REPLY,
                active = false,
                targetKey = "0|com.google.android.apps.messaging|42|null|10234",
            ),
            ControlPacket.PipCommand(PipAction.FLOAT_ACTIVE_PANE, PipCorner.BOTTOM_LEFT),
            ControlPacket.PipCommand(PipAction.SET_CORNER, PipCorner.TOP_RIGHT),
            ControlPacket.PipCommand(PipAction.DOCK_PRIMARY, PipCorner.TOP_LEFT),
            ControlPacket.PipCommand(PipAction.DOCK_SECONDARY, PipCorner.BOTTOM_LEFT),
            ControlPacket.PipCommand(PipAction.DOCK_FULL, PipCorner.TOP_LEFT),
            ControlPacket.PipCommand(PipAction.CLOSE, PipCorner.BOTTOM_RIGHT),
            ControlPacket.AssistantState(
                phase = AssistantPhase.LISTENING,
                subtitle = "Listening…",
                carMicInjected = true,
            ),
            ControlPacket.AssistantState(
                phase = AssistantPhase.SPEAKING,
                subtitle = "Gemini",
                carMicInjected = false,
            ),
            ControlPacket.AssistantState(phase = AssistantPhase.IDLE),
            ControlPacket.VoiceTranscript(
                targetKey = "0|com.google.android.apps.messaging|42|null|10234",
                text = "Yeah I'll grab pad thai on the way home",
                isFinal = false,
                error = VoiceTranscriptError.NONE,
            ),
            ControlPacket.VoiceTranscript(
                targetKey = "0|com.google.android.apps.messaging|42|null|10234",
                text = "",
                isFinal = true,
                error = VoiceTranscriptError.NO_MATCH,
            ),
            ControlPacket.PipState(
                active = true,
                corner = PipCorner.BOTTOM_LEFT,
                packageName = "com.google.android.youtube",
                appLabel = "YouTube",
            ),
            ControlPacket.PipState(active = false, corner = PipCorner.BOTTOM_LEFT),
            ControlPacket.SpeakText(
                requestId = "reply:0|msg|42",
                text = "Sending: On my way in ten minutes",
                duckMedia = false,
            ),
            ControlPacket.SpeakText(
                requestId = "",
                text = "",
                duckMedia = true,
            ),
            ControlPacket.SpeakState(
                requestId = "reply:0|msg|42",
                speaking = true,
            ),
            ControlPacket.SpeakState(
                requestId = "reply:0|msg|42",
                speaking = false,
            ),
            ControlPacket.VoiceConfig(VoicePauseMode.FAST),
            ControlPacket.VoiceConfig(VoicePauseMode.NATURAL),
            ControlPacket.VoiceConfig(VoicePauseMode.MANUAL),
            ControlPacket.NavigationState(
                active = true,
                inBackground = true,
                packageName = "com.google.android.apps.maps",
                distance = "350 m",
                instruction = "Turn right onto Pembina Hwy",
                etaSummary = "12 min · 4.2 km · 12:23 PM",
                iconBytes = byteArrayOf(7, 8, 9, 10),
            ),
            ControlPacket.NavigationState(active = false),
            ControlPacket.PhoneStatus(batteryPercent = 84, isCharging = true),
            ControlPacket.PhoneStatus(batteryPercent = -1, isCharging = false),
            ControlPacket.OpenReceiverSettings,
        )

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        packets.forEach { ControlFraming.write(dos, it, flush = false) }
        dos.flush()

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        packets.forEach { expected ->
            assertEquals(expected, ControlFraming.read(dis))
        }
        assertNull(ControlFraming.read(dis))
    }

    @Test
    fun truncatesLongUtf8DeviceNameCleanly() {
        val longName = "🚗".repeat(50) // 200 UTF-8 bytes
        val encoded = ControlFraming.encodeToBytes(
            ControlPacket.Hello(role = PeerRole.SENDER, deviceName = longName)
        )
        val decoded = ControlFraming.decodeFromBytes(encoded) as ControlPacket.Hello
        assertTrue(decoded.deviceName.toByteArray(Charsets.UTF_8).size <= GlassConstants.MAX_DEVICE_NAME_BYTES)
        assertTrue(decoded.deviceName.startsWith("🚗"))
    }

    @Test
    fun rejectsOutOfBoundsTouchCoordinates() {
        assertThrows(ProtocolException::class.java) {
            ControlPacket.TouchEvent(TouchAction.DOWN, 0, -0.01f, 0.5f)
        }
        assertThrows(ProtocolException::class.java) {
            ControlPacket.TouchEvent(TouchAction.MOVE, 0, 0.5f, 1.01f)
        }
        assertThrows(ProtocolException::class.java) {
            ControlPacket.TouchEvent(TouchAction.UP, 0, Float.NaN, 0.5f)
        }
    }

    @Test
    fun rejectsMalformedControlPacketTypeOrLength() {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).apply {
            writeInt(2)
            writeByte(0x7F) // unknown packet type
            writeShort(0)
        }
        assertThrows(ProtocolException::class.java) {
            ControlFraming.read(DataInputStream(ByteArrayInputStream(baos.toByteArray())))
        }
    }

    @Test
    fun carLayoutModeNextCyclesStrictly5050() {
        assertEquals(CarLayoutMode.SPLIT_50_50, CarLayoutMode.FULL.next())
        assertEquals(CarLayoutMode.STACK_50_50, CarLayoutMode.SPLIT_50_50.next())
        assertEquals(CarLayoutMode.FULL, CarLayoutMode.STACK_50_50.next())
        assertEquals(CarLayoutMode.STACK_50_50, CarLayoutMode.SPLIT_60_40.next())
        assertEquals(CarLayoutMode.FULL, CarLayoutMode.STACK_60_40.next())
    }
}
