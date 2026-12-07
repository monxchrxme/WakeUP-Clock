package ru.wakeup.clock

import android.app.KeyguardManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class RingActivity : ComponentActivity() {
    private var scanningToken: String? = null
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val token = scanningToken
        scanningToken = null
        val store = AlarmStore(this)
        val activeToken = store.activeSession()?.token
        val session = store.sessions().firstOrNull { it.token == token && (it.token == activeToken || it.automaticRepeat) }
        if (result.contents != null && session != null && session.token == token) {
            val station = StationStore(this).get()
            if (station != null && QrProtocol.verify(result.contents, station, System.currentTimeMillis(), session.startedAt))
                dismiss(session)
            else Toast.makeText(this, "Код чужой или устарел. Обнови страницу и проверь автоматическое время на обоих устройствах.", Toast.LENGTH_LONG).show()
        }
        render()
    }
    private val changed = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scanningToken = savedInstanceState?.getString("scanningToken")
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(true)
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (AlarmStore(this@RingActivity).activeSession() == null) finish()
                else Toast.makeText(this@RingActivity, "Будильник продолжает звонить", Toast.LENGTH_SHORT).show()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("scanningToken", scanningToken)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, changed, IntentFilter(RingService.STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (AlarmStore(this).activeSession() != null) RingService.start(this)
        render()
    }
    override fun onStop() { unregisterReceiver(changed); super.onStop() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); render() }

    private fun render() {
        val store = AlarmStore(this)
        val all = store.sessions()
        val requested = intent.getStringExtra("sessionToken")
        val session = all.firstOrNull { it.token == requested && it.automaticRepeat } ?: store.activeSession()
            ?: all.firstOrNull { it.automaticRepeat } ?: run { finish(); return }
        val waiting = store.activeSession()?.token != session.token
        // Wake once for a sounding alarm. Let the usual screen timeout work, including quiet pauses.
        if (Build.VERSION.SDK_INT >= 27) setTurnScreenOn(!waiting)
        else @Suppress("DEPRECATION") {
            if (waiting) window.clearFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            else window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        val root = Ui.root(this)
        root.addView(Ui.text(this, "WakeUP Clock · ${if (waiting) "Ожидание автоповтора" else if (session.test) "Проверка" else if (session.isWakeCheck) "Проверка подъёма" else if (session.automaticRepeat) "Повторный звонок" else "Будильник"}", 16f, true))
        root.addView(Ui.text(this, Ui.time(session.alarm), 76f))
        root.addView(Ui.title(this, session.alarm.label.ifBlank { if (session.isWakeCheck) "Ты уже встал?" else "Пора вставать." }))
        if (session.alarm.randomSound) session.selectedSound?.title?.takeIf { it.isNotBlank() }?.let {
            root.addView(Ui.text(this, "Сейчас играет: $it", 16f, true))
        }
        if (!waiting && AlarmStore(this).irritationActive()) root.addView(Ui.text(this,
            "Раздражение · две мелодии одновременно", 16f).apply { setTextColor(Ui.ORANGE) })
        if (!waiting && AlarmStore(this).soundFallback()) root.addView(Ui.text(this,
            "Выбранная мелодия недоступна. Играет запасной сигнал — после звонка выбери мелодию заново.", 16f).apply { setTextColor(Ui.RED) })
        if (waiting) root.addView(Ui.text(this, "Звук на паузе. Подтверди подъём сейчас, чтобы отменить повтор.", 18f, true))
        root.addView(Ui.text(this, if (session.alarm.dismissMode == DismissMode.QR)
            "Дойди до ноутбука, открой сайт и отсканируй свежий QR-код. ${if (waiting) "Подтверждение пройдёт без звука." else "Звук продолжится во время сканирования."}"
            else "Отключи будильник, когда будешь готов начать день.", 18f, true))

        if (session.alarm.dismissMode == DismissMode.QR) {
            root.addView(Ui.button(this, "Сканировать QR", true) { unlockAndScan(session) })
            root.addView(Ui.text(this, "Чужой код и экран привязки не отключат звонок.", 14f, true))
        } else root.addView(Ui.button(this, "Я встал · отключить", true) { dismiss(session) })
        if (session.test) root.addView(Ui.button(this, "Остановить проверку") { dismiss(session) })
        if (!waiting && FollowUpRules.canSnooze(session)) root.addView(Ui.button(this, "Отложить на ${session.alarm.snoozeMinutes} мин") {
            AlertDialog.Builder(this).setTitle("Отложить звонок?")
                .setMessage("Ещё доступно отсрочек: ${session.alarm.maxSnoozes - session.snoozeCount}. Следующий звонок через ${session.alarm.snoozeMinutes} минут.")
                .setPositiveButton("Отложить") { _, _ ->
                    if (!RingActions.snooze(this, session)) Toast.makeText(this, "Не удалось запланировать повтор — звук продолжится", Toast.LENGTH_LONG).show()
                    render()
                }.setNegativeButton("Отмена", null).show()
        })
        if (!session.test && !session.isWakeCheck && session.alarm.wakeCheckMinutes > 0)
            root.addView(Ui.text(this, "После отключения — ещё один звонок через ${session.alarm.wakeCheckMinutes} минут.", 15f, true))
        if (!session.test && session.alarm.autoRepeatMinutes > 0) root.addView(Ui.text(this,
            "Автоповтор: после ${session.alarm.ringLimitMinutes} мин звонка — пауза ${session.alarm.autoRepeatMinutes} мин.", 15f, true))
        val count = AlarmStore(this).sessions().count { it.dueAt <= System.currentTimeMillis() }
        if (count > 1) root.addView(Ui.text(this, "Ещё в очереди: ${count - 1}", 14f, true))
    }

    private fun unlockAndScan(session: RingSession) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) {
            if (Build.VERSION.SDK_INT >= 26) keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = launchScanner(session)
            })
        } else launchScanner(session)
    }

    private fun launchScanner(session: RingSession) {
        if (!getSystemService(UserManager::class.java).isUserUnlocked) return
        scanningToken = session.token
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Отсканируй свежий QR с ноутбука").setBeepEnabled(false).setOrientationLocked(false))
    }

    private fun dismiss(session: RingSession) {
        if (!RingActions.dismiss(this, session))
            Toast.makeText(this, "Не удалось запланировать проверку подъёма — звук продолжится", Toast.LENGTH_LONG).show()
        render()
    }
}
