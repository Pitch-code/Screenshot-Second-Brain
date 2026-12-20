package com.shelfie.app

import android.content.ComponentName
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import com.shelfie.core.media.REMINDER_ACTIVITY_ALIAS_CLASS_NAME
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderAliasManifestTest {

    @Suppress("DEPRECATION")
    @Test
    fun `reminder alias targets MainActivity but is not exported`() {
        val context = RuntimeEnvironment.getApplication()
        val packageManager: PackageManager = context.packageManager
        val alias = packageManager.getActivityInfo(
            ComponentName(context.packageName, REMINDER_ACTIVITY_ALIAS_CLASS_NAME),
            0,
        )
        val launcher = packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java),
            0,
        )

        assertThat(alias.exported).isFalse()
        assertThat(alias.targetActivity).isEqualTo(MainActivity::class.java.name)
        assertThat(launcher.exported).isTrue()
    }
}
