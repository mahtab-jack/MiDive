package com.midive.agent.ai

import com.midive.agent.accessibility.CoordinateMapper
import com.midive.agent.agent.ModelRouteKind
import com.midive.agent.data.AgentAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParsingAndCoordTest {

    @Test
    fun mapsNormalizedImageAndScreenCoordinatesAccurately() {
        assertEquals(
            540 to 1218,
            CoordinateMapper.toScreenPx(500, 500, "norm", 1080, 2436, 720, 1624)
        )
        assertEquals(
            900 to 150,
            CoordinateMapper.toScreenPx(600, 100, "image", 1080, 2436, 720, 1624)
        )
        assertEquals(
            164 to 164,
            CoordinateMapper.toScreenPx(164, 164, "screen", 1080, 2436, 720, 1624)
        )
        assertEquals(
            1 to 2435,
            CoordinateMapper.toScreenPx(-50, 9999, "screen", 1080, 2436, 720, 1624)
        )
    }

    @Test
    fun parsesWaitSubmitTapCoordSpaceAndTaskMetadata() {
        val client = AiAgentClient()

        val waitReply = client.parseStepReply(
            """<think>app loading</think>```json{"action":"wait","ms":1800,"reason":"Discord loading","plan":["Open Discord","Tap profile"],"current_step":1,"completed_step":"Opened Discord","fact":"Splash screen"}```"""
        )
        val waitAction = waitReply.action as AgentAction.Wait
        assertEquals(1800, waitAction.ms)
        assertEquals("Discord loading", waitAction.reason)
        assertEquals(listOf("Open Discord", "Tap profile"), waitReply.plan)
        assertEquals(1, waitReply.currentStep)
        assertEquals("Opened Discord", waitReply.completedStep)
        assertEquals("Splash screen", waitReply.fact)

        val typeAction = client.parseAction("""{"action":"type_text","id":4,"text":"lofi music","submit":true,}""") as AgentAction.TypeText
        assertEquals("lofi music", typeAction.text)
        assertTrue(typeAction.submit)

        val tapAction = client.parseAction("""{"action":"tap","x":850,"y":70,"coord_space":"norm"}""") as AgentAction.Tap
        assertEquals("norm", tapAction.coordSpace)
        assertEquals(850, tapAction.x)
        assertEquals(70, tapAction.y)
    }

    @Test
    fun parsesStructuredRouteDecision() {
        val client = AiAgentClient()
        val act = client.parseRouteDecision("""{"route":"act","reason":"Needs YouTube search"}""")
        assertEquals(ModelRouteKind.ACT, act.route)

        val ans = client.parseRouteDecision("""{"route":"answer","reply":"It is 1:15 PM."}""")
        assertEquals(ModelRouteKind.ANSWER, ans.route)
        assertEquals("It is 1:15 PM.", ans.reply)

        val ask = client.parseRouteDecision("""{"route":"ask_user","reply":"Which contact?"}""")
        assertEquals(ModelRouteKind.ASK_USER, ask.route)
    }

    @Test
    fun parsesNewDeviceFileGestureAppendAndVerifiedDoneActions() {
        val client = AiAgentClient()

        val torch = client.parseAction("""{"action":"flashlight","enabled":true}""") as AgentAction.Flashlight
        assertTrue(torch.enabled)

        val vol = client.parseAction("""{"action":"volume","stream":"music","op":"set","percent":65}""") as AgentAction.Volume
        assertEquals("music", vol.stream)
        assertEquals("set", vol.operation)
        assertEquals(65, vol.percent)

        val append = client.parseAction("""{"action":"type_text","id":3,"text":"more words","mode":"append","submit":false}""") as AgentAction.TypeText
        assertEquals("append", append.mode)
        assertEquals("more words", append.text)

        val alarm = client.parseAction("""{"action":"set_alarm","hour":6,"minute":30,"message":"Wake up"}""") as AgentAction.SetAlarm
        assertEquals(6, alarm.hour)
        assertEquals(30, alarm.minute)

        val file = client.parseAction("""{"action":"file_op","op":"write","file_name":"notes.txt","content":"hi","append":true}""") as AgentAction.FileOp
        assertEquals("write", file.operation)
        assertEquals("notes.txt", file.fileName)
        assertTrue(file.append)

        val done = client.parseAction("""{"action":"done","summary":"Done","verified":true,"evidence":"Player shows lofi"}""") as AgentAction.Done
        assertTrue(done.verified)
        assertEquals("Player shows lofi", done.evidence)

        assertTrue(client.parseAction("""{"action":"read_screen"}""") is AgentAction.ReadScreen)
        assertTrue(client.parseAction("""{"action":"clear_text","id":2}""") is AgentAction.ClearText)
        assertTrue(client.parseAction("""{"action":"long_press","id":5,"duration_ms":800}""") is AgentAction.LongPress)
        assertTrue(client.parseAction("""{"action":"double_tap","x":500,"y":500,"coord_space":"norm"}""") is AgentAction.DoubleTap)
        assertTrue(client.parseAction("""{"action":"pinch","zoom_in":false}""") is AgentAction.Pinch)
        assertTrue(client.parseAction("""{"action":"list_notifications","app_filter":"WhatsApp"}""") is AgentAction.ListNotifications)
        assertTrue(client.parseAction("""{"action":"reply_notification","target":"Rahul","message":"On my way"}""") is AgentAction.ReplyNotification)
    }
}
