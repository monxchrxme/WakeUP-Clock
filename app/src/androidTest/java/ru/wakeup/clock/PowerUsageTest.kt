package ru.wakeup.clock

import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream

@RunWith(AndroidJUnit4::class)
class PowerUsageTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store get() = AlarmStore(context)
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private var activity: Activity? = null
    private var competingFocus: AudioFocusRequest? = null

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText() }
    }

    @Before fun prepare() {
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        shell("input keyevent 224")
        shell("wm dismiss-keyguard")
        shell("appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow")
        instrumentation.runOnMainSync {
            clearSessions()
            store.alarms().forEach { AlarmScheduler.cancel(context, it.id); store.delete(it.id) }
            AlarmNotifications.channel(context)
        }
        activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitUntil { !isRinging() && !hasRingLock() }
    }

    private fun clearSessions() {
        store.sessions().forEach { AlarmScheduler.cancelSession(context, it); store.removeSession(it.token) }
        AlarmScheduler.cancelRecovery(context)
        context.stopService(Intent(context, RingService::class.java))
    }

    @After fun finish() {
        if (Build.HARDWARE != "ranchu" && Build.HARDWARE != "goldfish") return
        competingFocus?.let { audio.abandonAudioFocusRequest(it) }
        shell("input keyevent 224")
        instrumentation.runOnMainSync { clearSessions(); activity?.finish() }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue("Timed out waiting for power/audio state", condition())
    }

    @Suppress("DEPRECATION")
    private fun isRinging() = context.getSystemService(ActivityManager::class.java).getRunningServices(50)
        .any { it.service.className == RingService::class.java.name }
    private fun hasRingLock() = shell("dumpsys power").lineSequence()
        .any { it.contains("wakeup:ringing") && it.contains("PARTIAL_WAKE_LOCK") }
    private fun hasAlarmAudio() = audio.activePlaybackConfigurations.any { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }
    private fun hasRecovery() = PendingIntent.getBroadcast(context, -1,
        Intent(context, AlarmReceiver::class.java).setAction(AlarmScheduler.RECOVER),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null

    private fun assertQuiet() {
        waitUntil { !isRinging() && !hasRingLock() && !hasAlarmAudio() }
        assertNull(store.originalVolume())
        assertFalse(context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == AlarmNotifications.ID })
        assertFalse(hasRecovery())
    }

    @Test fun futureAlarmsAndStrayServiceStartUseNoPlaybackResources() {
        val now = System.currentTimeMillis()
        instrumentation.runOnMainSync {
            assertTrue(AlarmScheduler.schedule(context, Alarm(980, hour = 23, minute = 59)))
            val seed = store.enqueue(Alarm(981))
            val future = seed.copy(dueAt = now + 600_000)
            store.replaceSession(seed.token, future)
            assertTrue(AlarmScheduler.scheduleSession(context, future))
            AlarmScheduler.scheduleRecovery(context)
            // Simulate an already dispatched start arriving after the alarm became inactive.
            context.startForegroundService(Intent(context, RingService::class.java))
        }
        instrumentation.waitForIdleSync()
        assertQuiet()
        assertEquals(1, store.sessions().size)
        assertTrue(context.getSystemService(AlarmManager::class.java).nextAlarmClock!!.triggerTime > now)
    }

    @Test fun automaticPauseReleasesResourcesAndDoesNotKeepTheScreenOn() {
        instrumentation.runOnMainSync {
            store.enqueue(Alarm(982, dismissMode = DismissMode.BUTTON, autoRepeatMinutes = 5, ringLimitMinutes = 1, vibrate = false))
        }
        activity = instrumentation.startActivitySync(Intent(context, RingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitUntil { hasRingLock() && hasAlarmAudio() }
        instrumentation.runOnMainSync {
            assertEquals(0, activity!!.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            AlarmScheduler.scheduleRecovery(context)
            assertTrue(RingActions.automaticRepeat(context, store.activeSession()!!, 60_000))
        }
        assertQuiet()
        instrumentation.runOnMainSync {
            assertFalse(activity!!.isFinishing)
            assertEquals(0, activity!!.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        assertTrue(store.sessions().single().automaticRepeat)
    }

    @Test fun snoozeAndDismissalLeaveNoLocksAudioOrRecoveryWakeups() {
        for (snooze in listOf(true, false)) {
            instrumentation.runOnMainSync {
                clearSessions()
                store.enqueue(Alarm(983, dismissMode = DismissMode.BUTTON, snoozeMinutes = 10,
                    wakeCheckMinutes = 20, vibrate = false))
                RingService.start(context)
            }
            waitUntil { hasRingLock() && hasAlarmAudio() }
            instrumentation.runOnMainSync {
                AlarmScheduler.scheduleRecovery(context)
                val active = store.activeSession()!!
                assertTrue(if (snooze) RingActions.snooze(context, active) else RingActions.dismiss(context, active))
            }
            assertQuiet()
            assertEquals(!snooze, store.sessions().single().isWakeCheck)
        }
    }

    @Test fun audioFocusPauseReleasesCpuLockAndResumesPlaybackWhenReturned() {
        instrumentation.runOnMainSync {
            store.enqueue(Alarm(984, vibrate = false))
            RingService.start(context)
        }
        waitUntil { hasRingLock() && hasAlarmAudio() }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
            .setOnAudioFocusChangeListener { }.build()
        competingFocus = request
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(request))
        waitUntil { !hasRingLock() && !hasAlarmAudio() }
        assertTrue(isRinging())
        assertNotNull(store.activeSession())
        audio.abandonAudioFocusRequest(request)
        competingFocus = null
        waitUntil { hasRingLock() && hasAlarmAudio() }
    }

    @Test fun screenOffDoesNotStopTheAlarmAndConfirmationStillReleasesItsLock() {
        instrumentation.runOnMainSync { store.enqueue(Alarm(985, dismissMode = DismissMode.BUTTON, vibrate = false)) }
        activity = instrumentation.startActivitySync(Intent(context, RingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitUntil { hasRingLock() && hasAlarmAudio() }
        shell("input keyevent 223")
        waitUntil { !context.getSystemService(PowerManager::class.java).isInteractive }
        assertTrue(hasRingLock())
        assertTrue(hasAlarmAudio())
        instrumentation.runOnMainSync { assertTrue(RingActions.dismiss(context, store.activeSession()!!)) }
        assertQuiet()
    }
}
