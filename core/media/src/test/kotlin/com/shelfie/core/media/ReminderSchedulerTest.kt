package com.shelfie.core.media

import com.google.common.truth.Truth.assertThat
import java.time.Instant
import java.time.ZoneId
import org.junit.Test

class ReminderSchedulerTest {

    private val zone = ZoneId.of("America/New_York")

    @Test
    fun `preset calculations use local calendar time`() {
        // Noon on the day before the spring DST transition.
        val now = Instant.parse("2026-03-07T17:00:00Z").epochSecond

        val tomorrow = Instant.ofEpochSecond(
            reminderTargetEpochSeconds(ReminderPreset.TOMORROW, now, zone),
        ).atZone(zone)
        val oneWeek = Instant.ofEpochSecond(
            reminderTargetEpochSeconds(ReminderPreset.ONE_WEEK, now, zone),
        ).atZone(zone)
        val oneMonth = Instant.ofEpochSecond(
            reminderTargetEpochSeconds(ReminderPreset.ONE_MONTH, now, zone),
        ).atZone(zone)

        assertThat(tomorrow.toLocalDate().toString()).isEqualTo("2026-03-08")
        assertThat(tomorrow.hour).isEqualTo(12)
        assertThat(oneWeek.toLocalDate().toString()).isEqualTo("2026-03-14")
        assertThat(oneWeek.hour).isEqualTo(12)
        assertThat(oneMonth.toLocalDate().toString()).isEqualTo("2026-04-07")
        assertThat(oneMonth.hour).isEqualTo(12)
    }

    @Test
    fun `schedule spec has stable unique name and future delay`() {
        val spec = ReminderScheduleSpec(
            screenshotId = 42,
            targetEpochSeconds = 10_100,
            nowEpochSeconds = 10_000,
        )

        assertThat(spec.uniqueWorkName).isEqualTo("shelfie_reminder_42_10100")
        assertThat(spec.ownerTag).isEqualTo("shelfie_reminder_owner_42")
        assertThat(spec.initialDelayMillis).isEqualTo(100_000)
    }

    @Test
    fun `past restored reminder runs promptly instead of looping`() {
        assertThat(
            reminderInitialDelayMillis(
                targetEpochSeconds = 9_000,
                nowEpochSeconds = 10_000,
            ),
        ).isEqualTo(0)
    }

    @Test
    fun `extreme delay saturates instead of overflowing negative`() {
        assertThat(
            reminderInitialDelayMillis(
                targetEpochSeconds = Long.MAX_VALUE,
                nowEpochSeconds = 0,
            ),
        ).isEqualTo(Long.MAX_VALUE)
    }
}
