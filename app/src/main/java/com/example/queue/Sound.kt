package com.example.queue

import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.Calendar
import java.util.Locale
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Switch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

// نغمة التنبيه المختارة لهذا الجهاز؛ بلا اختيار تبقى الصافرة الأصلية
private var playing: Ringtone? = null

private fun Context.soundPrefs() = getSharedPreferences("sound", Context.MODE_PRIVATE)

// صامت إذا أُلغي الصوت، أو كان الوقت خارج الساعات المحددة (تصلح أيضاً لما بعد منتصف الليل)
fun Context.soundMuted(): Boolean {
    val p = soundPrefs()
    if (p.getBoolean("muted", false)) return true
    if (!p.getBoolean("timed", false)) return false
    val from = p.getInt("from", 9 * 60)
    val to = p.getInt("to", 23 * 60)
    val now = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    val inside = if (from <= to) now in from until to else now >= from || now < to
    return !inside
}

private fun clock(m: Int) = String.format(Locale.US, "%02d:%02d", m / 60, m % 60)

fun Context.alertSound(stream: Int = AudioManager.STREAM_ALARM) {
    if (soundMuted()) return
    val handler = Handler(Looper.getMainLooper())
    val ringtone = soundPrefs().getString("uri", null)
        ?.let { RingtoneManager.getRingtone(applicationContext, Uri.parse(it)) }
    if (ringtone != null) {
        playing?.stop()
        ringtone.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        ringtone.play()
        playing = ringtone
        handler.postDelayed({ ringtone.stop() }, 5000)
    } else {
        val tone = ToneGenerator(stream, 100)
        tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1500)
        handler.postDelayed({ tone.release() }, 2000)
    }
}

@Composable
fun SoundPicker() {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@rememberLauncherForActivityResult
        @Suppress("DEPRECATION")
        val uri = data.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        context.soundPrefs().edit().putString("uri", uri?.toString()).apply()
        context.alertSound()
    }
    var muted by remember { mutableStateOf(context.soundPrefs().getBoolean("muted", false)) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(muted, {
            muted = it
            context.soundPrefs().edit().putBoolean("muted", it).apply()
            if (it) playing?.stop()
        })
        Text("🔕 إلغاء صوت التنبيه")
    }
    var timed by remember { mutableStateOf(context.soundPrefs().getBoolean("timed", false)) }
    var from by remember { mutableStateOf(context.soundPrefs().getInt("from", 9 * 60)) }
    var to by remember { mutableStateOf(context.soundPrefs().getInt("to", 23 * 60)) }
    fun pick(key: String, current: Int, set: (Int) -> Unit) = TimePickerDialog(context, { _, h, m ->
        set(h * 60 + m)
        context.soundPrefs().edit().putInt(key, h * 60 + m).apply()
    }, current / 60, current % 60, true).show()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(timed, { timed = it; context.soundPrefs().edit().putBoolean("timed", it).apply() })
        Text("⏰ الصوت في ساعات محددة فقط")
    }
    if (timed) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ pick("from", from) { from = it } }) { Text("من ${clock(from)}") }
        OutlinedButton({ pick("to", to) { to = it } }) { Text("إلى ${clock(to)}") }
    }
    OutlinedButton({
        picker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true))
    }, Modifier.fillMaxWidth()) { Text("🔔 اختيار نغمة التنبيه") }
}
