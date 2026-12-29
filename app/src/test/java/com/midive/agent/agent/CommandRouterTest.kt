package com.midive.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRouterTest {

    @Test
    fun matchesEnglishAndHindiOpenAppShortcuts() {
        assertEquals(LocalRouteMatch.OpenApp("YouTube"), CommandRouter.matchUnambiguousShortcut("Open YouTube"))
        assertEquals(LocalRouteMatch.OpenApp("YouTube"), CommandRouter.matchUnambiguousShortcut("please open the YouTube app"))
        assertEquals(LocalRouteMatch.OpenApp("यूट्यूब"), CommandRouter.matchUnambiguousShortcut("यूट्यूब खोलो"))
        assertEquals(LocalRouteMatch.OpenApp("Discord"), CommandRouter.matchUnambiguousShortcut("Discord खोलो"))
    }

    @Test
    fun matchesEnglishAndHindiCloseAppAndSettingsShortcuts() {
        assertEquals(LocalRouteMatch.CloseApp("Discord"), CommandRouter.matchUnambiguousShortcut("Close Discord"))
        assertEquals(LocalRouteMatch.CloseApp("डिस्कॉर्ड"), CommandRouter.matchUnambiguousShortcut("डिस्कॉर्ड बंद करो"))
        assertEquals(LocalRouteMatch.CloseApp(""), CommandRouter.matchUnambiguousShortcut("close this app"))
        assertEquals(LocalRouteMatch.OpenSetting("wifi"), CommandRouter.matchUnambiguousShortcut("Open Wi-Fi settings"))
        assertEquals(LocalRouteMatch.OpenSetting("settings"), CommandRouter.matchUnambiguousShortcut("सेटिंग खोलो"))
        assertEquals(LocalRouteMatch.Screenshot, CommandRouter.matchUnambiguousShortcut("take a screenshot"))
        assertEquals(LocalRouteMatch.Screenshot, CommandRouter.matchUnambiguousShortcut("स्क्रीनशॉट लो"))
    }

    @Test
    fun rejectsMultiStepAndQuestionsFromShortcuts() {
        assertNull(CommandRouter.matchUnambiguousShortcut("Open Discord and click my profile picture"))
        assertNull(CommandRouter.matchUnambiguousShortcut("Open YouTube, search lofi music and play the first result"))
        assertNull(CommandRouter.matchUnambiguousShortcut("how to take a screenshot"))
        assertNull(CommandRouter.matchUnambiguousShortcut("Open Instagram settings"))
        assertTrue(CommandRouter.hasMultiStepIntent("Open Discord and click my profile picture"))
        assertTrue(CommandRouter.hasMultiStepIntent("यूट्यूब खोलो और लोफ़ी चलाओ"))
    }

    @Test
    fun distinguishesVisualQuestionFromImperativeScreenAction() {
        assertTrue(CommandRouter.matchUnambiguousShortcut("what's on my screen?") is LocalRouteMatch.VisualScreenQuestion)
        assertTrue(CommandRouter.matchUnambiguousShortcut("स्क्रीन पर क्या है") is LocalRouteMatch.VisualScreenQuestion)
        assertFalse(CommandRouter.isVisualScreenQuestion("Click search icon on my screen"))
    }

    @Test
    fun recognizesStopAndResumeCommands() {
        assertTrue(CommandRouter.isStopCommand("Stop"))
        assertTrue(CommandRouter.isStopCommand("रुको"))
        assertTrue(CommandRouter.isResumeTaskCommand("continue"))
        assertTrue(CommandRouter.isResumeTaskCommand("जारी रखो"))
        assertTrue(CommandRouter.looksLikeYes("हाँ"))
        assertTrue(CommandRouter.looksLikeNo("no"))
    }

    @Test
    fun matchesFlashlightVolumeMediaBrightnessAlarmTimerAndStatus() {
        assertEquals(LocalRouteMatch.Flashlight(true), CommandRouter.matchUnambiguousShortcut("turn on flashlight"))
        assertEquals(LocalRouteMatch.Flashlight(true), CommandRouter.matchUnambiguousShortcut("torch jalao"))
        assertEquals(LocalRouteMatch.Flashlight(false), CommandRouter.matchUnambiguousShortcut("टॉर्च बंद करो"))
        assertEquals(LocalRouteMatch.Flashlight(false), CommandRouter.matchUnambiguousShortcut("flashlight band karo"))

        assertEquals(LocalRouteMatch.Volume("music", "up", null), CommandRouter.matchUnambiguousShortcut("volume up"))
        assertEquals(LocalRouteMatch.Volume("music", "set", 40), CommandRouter.matchUnambiguousShortcut("set volume to 40"))
        assertEquals(LocalRouteMatch.Volume("music", "down", null), CommandRouter.matchUnambiguousShortcut("awaz kam karo"))
        assertEquals(LocalRouteMatch.Volume("music", "mute", null), CommandRouter.matchUnambiguousShortcut("mute"))

        assertEquals(LocalRouteMatch.MediaControl("pause"), CommandRouter.matchUnambiguousShortcut("pause music"))
        assertEquals(LocalRouteMatch.MediaControl("next"), CommandRouter.matchUnambiguousShortcut("next song"))
        assertEquals(LocalRouteMatch.MediaControl("pause"), CommandRouter.matchUnambiguousShortcut("gaana roko"))

        assertEquals(LocalRouteMatch.Brightness("set", 70), CommandRouter.matchUnambiguousShortcut("brightness 70"))
        assertEquals(LocalRouteMatch.SetAlarm(6, 0, ""), CommandRouter.matchUnambiguousShortcut("set an alarm for 6 am"))
        assertEquals(LocalRouteMatch.SetTimer(300, ""), CommandRouter.matchUnambiguousShortcut("set timer for 5 minutes"))

        assertEquals(LocalRouteMatch.DeviceStatus("battery"), CommandRouter.matchUnambiguousShortcut("battery kitni hai"))
        assertEquals(LocalRouteMatch.DeviceStatus("time"), CommandRouter.matchUnambiguousShortcut("what time is it"))
        assertEquals(LocalRouteMatch.QuickSettings, CommandRouter.matchUnambiguousShortcut("quick settings"))
        assertEquals(LocalRouteMatch.OpenApp("youtube"), CommandRouter.matchUnambiguousShortcut("youtube kholo"))
        assertEquals(LocalRouteMatch.CloseApp("discord"), CommandRouter.matchUnambiguousShortcut("discord band karo"))
    }
}
