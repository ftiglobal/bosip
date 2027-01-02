package com.babytracker.milk

import com.babytracker.milk.data.MilkPrep
import com.babytracker.milk.data.ReminderKind
import com.babytracker.milk.data.ReminderPlan
import com.babytracker.milk.data.SheetMapper
import com.babytracker.milk.data.Sleep
import com.babytracker.milk.data.SolidBase
import com.babytracker.milk.data.SolidStart
import com.babytracker.milk.ui.Vi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ReminderPlanTest {
    private val zone = ZoneId.of("Asia/Ho_Chi_Minh")
    private fun at(h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, 12, h, m).atZone(zone).toInstant().toEpochMilli()

    @Test fun milkUntouchedSchedulesBeforeAndAtExpiry() {
        val prep = MilkPrep(timestamp = at(10, 0))
        val items = ReminderPlan.milkReminders(prep, now = at(10, 0))
        assertEquals(2, items.size)
        assertEquals(ReminderKind.MILK_SOON, items[0].kind)
        assertEquals(at(11, 55), items[0].triggerAt)
        assertEquals(at(12, 0), items[0].targetAt)
        assertEquals(ReminderKind.MILK_EXPIRED, items[1].kind)
        assertEquals(at(12, 0), items[1].triggerAt)
    }

    @Test fun milkTouchedSchedulesOneHourExpiry() {
        val prep = MilkPrep(timestamp = at(10, 0), touchedAt = at(10, 15))
        val items = ReminderPlan.milkReminders(prep, now = at(10, 15))
        assertEquals(2, items.size)
        assertEquals(ReminderKind.MILK_SOON, items[0].kind)
        assertEquals(at(10, 55), items[0].triggerAt)
        assertEquals(ReminderKind.MILK_EXPIRED, items[1].kind)
        assertEquals(at(11, 0), items[1].triggerAt)
    }

    @Test fun milkWithinFiveMinutesOnlySchedulesExactExpiry() {
        val prep = MilkPrep(timestamp = at(10, 0))
        val items = ReminderPlan.milkReminders(prep, now = at(11, 56))
        assertEquals(1, items.size)
        assertEquals(ReminderKind.MILK_EXPIRED, items[0].kind)
        assertEquals(at(12, 0), items[0].triggerAt)
    }

    @Test fun milkExpiredOrNullSchedulesNothing() {
        assertTrue(ReminderPlan.milkReminders(null, now = at(10, 0)).isEmpty())
        val prep = MilkPrep(timestamp = at(10, 0))
        assertTrue(ReminderPlan.milkReminders(prep, now = at(12, 0)).isEmpty())
    }

    @Test fun solidDefaultTwentyMinutesSchedulesFifteenAndTwenty() {
        val items = ReminderPlan.solidReminders(at(11, 0), ReminderPlan.DEFAULT_SOLID_EAT_MINUTES, now = at(11, 0))
        assertEquals(2, items.size)
        assertEquals(ReminderKind.SOLID_SOON, items[0].kind)
        assertEquals(at(11, 15), items[0].triggerAt)
        assertEquals(at(11, 20), items[0].targetAt)
        assertEquals(ReminderKind.SOLID_EXPIRED, items[1].kind)
        assertEquals(at(11, 20), items[1].triggerAt)
    }

    @Test fun solidFiveMinutesSkipsFiveMinutePreWarning() {
        val items = ReminderPlan.solidReminders(at(11, 0), durationMinutes = 5, now = at(11, 0))
        assertEquals(1, items.size)
        assertEquals(ReminderKind.SOLID_EXPIRED, items[0].kind)
        assertEquals(at(11, 5), items[0].triggerAt)
    }

    @Test fun solidNullOrExpiredSchedulesNothing() {
        assertTrue(ReminderPlan.solidReminders(null, 20, now = at(11, 0)).isEmpty())
        assertTrue(ReminderPlan.solidReminders(at(11, 0), 20, now = at(11, 20)).isEmpty())
    }

    @Test fun awakeSchedulesBeforeAndAtTwoHoursByDefault() {
        val sleep = Sleep(start = at(8, 0), end = at(9, 30))
        val items = ReminderPlan.awakeReminders(sleep, ReminderPlan.DEFAULT_AWAKE_MINUTES, now = at(9, 30))
        assertEquals(2, items.size)
        assertEquals(ReminderKind.AWAKE_SOON, items[0].kind)
        assertEquals(at(11, 25), items[0].triggerAt)
        assertEquals(at(11, 30), items[0].targetAt)
        assertEquals(120, items[0].durationMinutes)
        assertEquals(ReminderKind.AWAKE_DUE, items[1].kind)
        assertEquals(at(11, 30), items[1].triggerAt)
    }

    @Test fun awakeCustomDurationAndAsleepBehavior() {
        val asleep = Sleep(start = at(10, 0), end = null)
        assertTrue(ReminderPlan.awakeReminders(asleep, 120, now = at(10, 5)).isEmpty())

        val woke = Sleep(start = at(8, 0), end = at(9, 0))
        val items = ReminderPlan.awakeReminders(woke, awakeMinutes = 90, now = at(9, 0))
        assertEquals(2, items.size)
        assertEquals(at(10, 25), items[0].triggerAt)
        assertEquals(at(10, 30), items[1].triggerAt)
    }

    @Test fun solidBaseLabelsStayChaoAndBotInAllLanguages() {
        assertEquals("Cháo", Vi.solidBase(SolidBase.CHAO))
        assertEquals("Bột", Vi.solidBase(SolidBase.BOT))
        assertEquals("Cháo", com.babytracker.milk.ui.En.solidBase(SolidBase.CHAO))
        assertEquals("Bột", com.babytracker.milk.ui.En.solidBase(SolidBase.BOT))
    }

    @Test fun solidStartRoundTripsThroughSheetMapper() {
        val start = SolidStart(timestamp = at(11, 35), uid = "ss-1", updatedAt = 12345L)
        val row = SheetMapper.row(start, zone)
        assertEquals("2026-12-12", row.date)
        assertEquals("11:35", row.time)
        assertEquals(SheetMapper.SOLID_START, row.type)
        assertEquals(0, row.ml)
        val parsed = SheetMapper.parse(row, zone) as SheetMapper.AsSolidStart
        assertEquals(at(11, 35), parsed.s.timestamp)
        assertEquals("ss-1", parsed.s.uid)
        assertEquals(12345L, parsed.s.updatedAt)
    }

    @Test fun milkCatchUpFiresWithinWindowAndDeduplicates() {
        val prep = MilkPrep(timestamp = at(10, 0)) // expires at 12:00, soon at 11:55
        val none: (ReminderKind) -> Long = { -1L }

        // Synced at 11:57 (inside last 5 min): fires MILK_SOON immediately, not MILK_EXPIRED
        val soon = ReminderPlan.milkCatchUp(prep, now = at(11, 57), lastNotified = none)
        assertEquals(1, soon.size)
        assertEquals(ReminderKind.MILK_SOON, soon[0].kind)
        assertEquals(at(12, 0), soon[0].targetAt)

        // Already notified MILK_SOON for 12:00 -> does not fire again
        assertTrue(ReminderPlan.milkCatchUp(prep, now = at(11, 58)) { if (it == ReminderKind.MILK_SOON) at(12, 0) else -1L }.isEmpty())

        // Synced at 12:03 (within 10 min grace after expiry): fires MILK_EXPIRED only
        val expired = ReminderPlan.milkCatchUp(prep, now = at(12, 3), lastNotified = none)
        assertEquals(1, expired.size)
        assertEquals(ReminderKind.MILK_EXPIRED, expired[0].kind)

        // Synced at 12:15 (beyond 10 min grace): does not spam old expiry
        assertTrue(ReminderPlan.milkCatchUp(prep, now = at(12, 15), lastNotified = none).isEmpty())
    }
}
