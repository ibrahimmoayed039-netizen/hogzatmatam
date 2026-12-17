package com.example.queue

import android.content.*
import android.provider.Settings
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

// تجربة مجانية بعدد محدد من الطلبات، ثم كود تفعيل مرتبط برقم الجهاز.
// الكود توقيع ECDSA P-256 لرقم الجهاز، يولده موقع التفعيل بالمفتاح الخاص، والتطبيق يحمل المفتاح العام فقط.
const val TRIAL_LIMIT = 10
private const val PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEX4nhYHg5X+3+aZnXNHSI/om6sEisxgMJQ87yzSZVyswrfb1fCZw2bDmN7lpsUlVpErhJPyu1mZXh8/1fsh2ftA=="

var LICENSED by mutableStateOf(false)
var USED by mutableIntStateOf(0)

// ملف مستقل للترخيص حتى يُنسخ احتياطياً وحده (بدون الرموز وقاعدة الزبائن)
private fun Context.prefs() = getSharedPreferences("license", Context.MODE_PRIVATE)

// رقم الجهاز بصيغة XXXX-XXXX-XXXX-XXXX (يبقى ثابتاً بعد إعادة تثبيت التطبيق)
fun deviceId(c: Context): String {
    val raw = Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
    val h = MessageDigest.getInstance("SHA-256").digest("queue-v1:$raw".toByteArray())
        .joinToString("") { "%02X".format(it) }
    return h.take(16).chunked(4).joinToString("-")
}

// التوقيع القادم من المتصفح خام (r ثم s)، وجافا تتوقعه بصيغة DER
private fun der(raw: ByteArray): ByteArray {
    fun int(b: ByteArray): ByteArray {
        var i = 0
        while (i < b.size - 1 && b[i].toInt() == 0) i++
        var v = b.copyOfRange(i, b.size)
        if (v[0] < 0) v = byteArrayOf(0) + v
        return byteArrayOf(2, v.size.toByte()) + v
    }
    val r = int(raw.copyOfRange(0, 32)); val s = int(raw.copyOfRange(32, 64))
    return byteArrayOf(0x30, (r.size + s.size).toByte()) + r + s
}

private fun verify(id: String, code: String): Boolean = try {
    val raw = Base64.decode(code, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(PUBLIC_KEY, Base64.DEFAULT)))
    raw.size == 64 && Signature.getInstance("SHA256withECDSA").run {
        initVerify(key); update(id.toByteArray()); verify(der(raw))
    }
} catch (e: Exception) {
    false
}

fun Context.loadLicense() {
    // ترحيل من النسخة السابقة التي حفظت الترخيص في ملف الإعدادات
    val old = getSharedPreferences("settings", Context.MODE_PRIVATE)
    if (!prefs().contains("used") && old.contains("used")) {
        val e = prefs().edit().putInt("used", old.getInt("used", 0))
        old.getString("license", null)?.let { e.putString("license", it) }
        e.apply()
    }
    USED = prefs().getInt("used", 0)
    LICENSED = prefs().getString("license", null)?.let { verify(deviceId(this), it) } ?: false
}

fun Context.activate(code: String): Boolean {
    val clean = code.filterNot { it.isWhitespace() }
    if (!verify(deviceId(this), clean)) return false
    prefs().edit().putString("license", clean).apply()
    LICENSED = true
    return true
}

fun Context.licenseCode(): String = prefs().getString("license", "") ?: ""

// عند الاستعادة لا ينقص العدّاد أبداً (نسخة قديمة لا تعيد التجربة)
fun Context.mergeUsed(n: Int) {
    if (n > USED) { USED = n; prefs().edit().putInt("used", n).apply() }
}

fun Context.countRegistration() {
    USED++
    prefs().edit().putInt("used", USED).apply()
}

@Composable
fun LicensePanel() {
    val context = LocalContext.current
    val id = remember { deviceId(context) }
    var code by remember { mutableStateOf("") }
    Panel {
        if (LICENSED) Text("✅ البرنامج مفعّل على هذا الجهاز", fontWeight = FontWeight.Bold)
        else {
            Text(if (USED >= TRIAL_LIMIT) "انتهت النسخة التجريبية (${TRIAL_LIMIT} طلبات). أرسل رقم الجهاز إلى شركة المسار الذهبي لتحصل على كود التفعيل."
                else "نسخة تجريبية: ${USED} من ${TRIAL_LIMIT} طلبات", fontWeight = FontWeight.Bold)
            Text("رقم الجهاز: ${id}")
            Text("أعدت تثبيت التطبيق؟ أدخل كود التفعيل نفسه، فهو يعمل دائماً على هذا الجهاز، أو استعد نسخة احتياطية من تبويب المدير.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("📋 نسخ", Gray, Modifier.weight(1f)) {
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("device", id))
                    Toast.makeText(context, "تم النسخ", Toast.LENGTH_SHORT).show()
                }
                Btn("📤 مشاركة", Gray, Modifier.weight(1f)) {
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "رقم جهاز طابور المطعم: ${id}"), null))
                }
            }
            OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("كود التفعيل") })
            Btn("تفعيل", Primary, Modifier.fillMaxWidth()) {
                val ok = context.activate(code)
                Toast.makeText(context, if (ok) "تم التفعيل" else "الكود غير صحيح لهذا الجهاز", Toast.LENGTH_LONG).show()
            }
        }
    }
}
