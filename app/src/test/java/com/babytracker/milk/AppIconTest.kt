package com.babytracker.milk

import com.babytracker.milk.data.AppIcon
import com.babytracker.milk.data.IconStyle
import com.babytracker.milk.data.ReminderScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AppIconTest {
    private val aliases = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("activity-alias")
        .let { list -> (0 until list.length).map { list.item(it) as Element } }

    @Test fun everyIconHasALauncherEntry() {
        assertEquals(AppIcon.ALL.map { ".${it.alias}" }.toSet(), aliases.map { it.getAttribute("android:name") }.toSet())
    }

    @Test fun onlyTheOriginalIconIsOnAtFirst() {
        assertEquals(listOf(".MainActivity"), aliases.filter { it.getAttribute("android:enabled") != "false" }
            .map { it.getAttribute("android:name") })
    }

    @Test fun adaptiveLauncherIconProvidesMonochromeLayer() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/mipmap-anydpi-v26/ic_launcher.xml"))
        val mono = doc.getElementsByTagName("monochrome")
        assertEquals(1, mono.length)
        assertEquals("@drawable/ic_launcher_monochrome", (mono.item(0) as Element).getAttribute("android:drawable"))
        assertTrue(File("src/main/res/drawable/ic_launcher_monochrome.xml").isFile)
        assertTrue(File("src/main/res/drawable/ic_notification.xml").isFile)
    }

    @Test fun notificationLargeIconFollowsSelectedStyle() {
        assertEquals(R.drawable.ic_launcher_outline_80, ReminderScheduler.notificationLargeIconRes(IconStyle.OUTLINE))
        assertEquals(R.drawable.ic_launcher_badge, ReminderScheduler.notificationLargeIconRes(IconStyle.DEFAULT))
    }
}
