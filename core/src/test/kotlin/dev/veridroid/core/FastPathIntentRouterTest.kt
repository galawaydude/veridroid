package dev.veridroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FastPathIntentRouterTest {

    @Test
    fun matchesClearAlarmAndTimerCommands() {
        val alarm = FastPathIntentRouter.tryMatch("Set an alarm for 7:30 labeled Gym")
        assertNotNull(alarm)
        assertEquals("set_alarm", alarm!!.first.fn)
        assertEquals(7, alarm.first.args["hour"])
        assertEquals(30, alarm.first.args["minute"])
        assertEquals("Gym", alarm.first.args["label"])

        val pmAlarm = FastPathIntentRouter.tryMatch("set alarm at 6:15 pm")
        assertNotNull(pmAlarm)
        assertEquals(18, pmAlarm!!.first.args["hour"])
        assertEquals(15, pmAlarm.first.args["minute"])

        val timer = FastPathIntentRouter.tryMatch("set a 10 minute timer for pasta")
        assertNotNull(timer)
        assertEquals("set_timer", timer!!.first.fn)
        assertEquals(600, timer.first.args["seconds"])
        assertEquals("pasta", timer.first.args["label"])
    }

    @Test
    fun matchesSettingsNavigationAndSearch() {
        assertEquals("open_wifi_settings", FastPathIntentRouter.tryMatch("Open Wi-Fi settings")?.first?.fn)
        assertEquals("map_navigate", FastPathIntentRouter.tryMatch("Navigate to Bangalore Airport")?.first?.fn)
        assertEquals("web_search", FastPathIntentRouter.tryMatch("Search Google for llama.cpp")?.first?.fn)
    }

    @Test
    fun returnsNullForAmbiguousOrGuiTasks() {
        assertNull(FastPathIntentRouter.tryMatch("Open WhatsApp and tell Mom I am running late"))
        assertNull(FastPathIntentRouter.tryMatch("Scroll down and click the blue button"))
        assertNull(FastPathIntentRouter.tryMatch("Set an alarm for 25:99"))
    }
}
