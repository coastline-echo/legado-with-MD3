package io.legado.app.ui.main

import android.app.Application
import android.content.Intent
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MainIntentTest {
    @Test
    fun `opening source files repeatedly replaces the preview and one back returns to the original page`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val parent = MainRouteBookSourceManage()
        val stack = mutableListOf<androidx.navigation3.runtime.NavKey>(MainRouteHome, parent)
        val requests = List(4) { index ->
            MainIntent.createBookSourceManageIntent(app, "file:///cache/import_$index.json")
        }
        assertTrue(requests.all { it.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0 })
        assertEquals(0, MainIntent.createBookSourceManageIntent(app).flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val routes = requests.map { MainNavigator.resolveStartRoute(it) }
        routes.forEach { MainNavigator.navigateToRoute(stack, it) }
        assertEquals(listOf(MainRouteHome, parent, routes.last()), stack)
        assertFalse(MainNavigator.navigateBack(activity, stack, fromRoute = routes.first()))
        assertTrue(MainNavigator.navigateBack(activity, stack, fromRoute = routes.last()))
        assertEquals(listOf(MainRouteHome, parent), stack)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `a cold file import followed by more files finishes after a single dismissal`() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val initial = MainRouteBookSourceManage("file:///cache/import_a.json")
        val latest = MainRouteBookSourceManage("file:///cache/import_b.json")
        val stack = mutableListOf<androidx.navigation3.runtime.NavKey>(initial)
        repeat(3) { MainNavigator.navigateToRoute(stack, latest) }
        assertEquals(listOf(latest), stack)
        assertTrue(MainNavigator.navigateBack(activity, stack, fromRoute = latest))
        assertTrue(activity.isFinishing)
    }

    @Test fun `translation focus is saved on the manga settings route without a separate page`() {
        val route = MainRouteSettingsManga(openTranslation = true)
        val stack = mutableListOf<androidx.navigation3.runtime.NavKey>(MainRouteHome)
        MainNavigator.navigateToRoute(stack, route)
        assertEquals(listOf(MainRouteHome, MainRouteSettings, route), stack)
        val json = kotlinx.serialization.json.Json
        assertEquals(route, json.decodeFromString<MainRoute>(json.encodeToString<MainRoute>(route)))
    }
    @Test fun `manga settings route restores and opens with the settings parent`() {
        val intent = Intent().putExtra(MainIntent.EXTRA_START_ROUTE, MainRouteConst.ROUTE_SETTINGS_MANGA)
        assertEquals(MainRouteSettingsManga(), MainNavigator.resolveStartRoute(intent))
        val stack = mutableListOf<androidx.navigation3.runtime.NavKey>(MainRouteHome)
        MainNavigator.navigateToRoute(stack, MainRouteSettingsManga())
        assertEquals(listOf(MainRouteHome, MainRouteSettings, MainRouteSettingsManga()), stack)
        val json = kotlinx.serialization.json.Json
        assertEquals(MainRouteSettingsManga(), json.decodeFromString<MainRoute>(json.encodeToString<MainRoute>(MainRouteSettingsManga())))
    }

    @Test
    fun `media control reader reuses task and requests home parent`() {
        val context: Application = RuntimeEnvironment.getApplication()

        val intent = MainIntent.createReadBookMediaControlIntent(context)

        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(expectedFlags, intent.flags and expectedFlags)
        assertEquals(
            MainRouteConst.ROUTE_READ_BOOK,
            intent.getStringExtra(MainIntent.EXTRA_START_ROUTE),
        )
        assertTrue(intent.getBooleanExtra(MainIntent.EXTRA_READ_ALOUD, false))
        assertTrue(MainIntent.shouldOpenRouteWithHomeParent(intent))
    }

    @Test
    fun `regular reader keeps existing activity and navigation semantics`() {
        val context: Application = RuntimeEnvironment.getApplication()

        val intent = MainIntent.createReadBookIntent(context, readAloud = true)

        val mediaControlFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(0, intent.flags and mediaControlFlags)
        assertFalse(MainIntent.shouldOpenRouteWithHomeParent(intent))
    }
}
