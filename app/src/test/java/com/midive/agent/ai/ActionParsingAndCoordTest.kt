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
}
