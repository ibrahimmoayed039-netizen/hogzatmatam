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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

// تجربة مجانية بعدد TRIAL_LIMIT طلباً، ثم كود تفعيل مرتبط برقم الجهاز.
// الكود توقيع ECDSA P-256 لرقم الجهاز، يولده موقع التفعيل بالمفتاح الخاص، والتطبيق يحمل المفتاح العام فقط.
const val TRIAL_LIMIT = 15
// رابط خادم التجربة (Google Apps Script، انظر tools/trial_server.gs وtools/SETUP.md).
// مع الرابط: عدّاد الطلبات يُحفظ على الخادم برقم الجهاز، فلا يتصفّر بمسح التطبيق أو إعادة تثبيته.
// بدون رابط (فارغ): العدّاد محلي فقط، ويتصفّر بمسح بيانات التطبيق.
const val TRIAL_URL = ""
private const val TRIAL_KEY = "change-this-secret" // نفس SECRET في trial_server.gs
private const val PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEeFSmBOgKA8W9ualTHeoCiK6nESYHQmYG2dBm3L+lShcTf8E8VYJdyJaruFJUOEYfsTeQ1jlDdPjKJ3FEs1rgjA=="

var LICENSED by mutableStateOf(false)
var USED by mutableIntStateOf(0)
var TRIAL_EXTRA by mutableIntStateOf(0)       // طلبات إضافية يمنحها المدير من الجدول
var TRIAL_READY by mutableStateOf(false)      // تمت مزامنة العدّاد مع الخادم مرة واحدة على الأقل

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

fun trialCap() = TRIAL_LIMIT + TRIAL_EXTRA

fun Context.trialOpen() = LICENSED || (TRIAL_READY && USED < trialCap())

private fun fetchTrial(c: Context, n: Int): Pair<Int, Int>? = try {
    val url = URL("$TRIAL_URL?key=${URLEncoder.encode(TRIAL_KEY, "UTF-8")}&id=${deviceId(c)}&n=$n")
    val conn = url.openConnection() as HttpURLConnection
    conn.connectTimeout = 10_000; conn.readTimeout = 10_000
    val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
    conn.disconnect()
    Pair(j.getInt("used"), j.optInt("extra", 0))
} catch (e: Exception) {
    null
}

// يرسل عدّاد الجهاز للخادم ويأخذ الأكبر بينه وبين المحفوظ عليه. يعيد false عند تعذر الاتصال.
suspend fun Context.refreshTrial(): Boolean {
    if (TRIAL_URL.isEmpty() || LICENSED) return true
    val mine = USED
    val r = withContext(Dispatchers.IO) { fetchTrial(this@refreshTrial, mine) } ?: return false
    if (r.first > USED) USED = r.first
    TRIAL_EXTRA = r.second
    TRIAL_READY = true
    prefs().edit().putInt("used", USED).putInt("extra", TRIAL_EXTRA).putBoolean("ready", true).apply()
    return true
}

fun Context.loadLicense() {
    USED = prefs().getInt("used", 0)
    TRIAL_EXTRA = prefs().getInt("extra", 0)
    // بدون خادم لا حاجة للمزامنة، ومعه لا تبدأ التجربة قبل أول اتصال ناجح
    TRIAL_READY = TRIAL_URL.isEmpty() || prefs().getBoolean("ready", false)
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
    val scope = rememberCoroutineScope()
    Panel {
        if (LICENSED) Text("✅ البرنامج مفعّل على هذا الجهاز", fontWeight = FontWeight.Bold)
        else {
            Text(when {
                !TRIAL_READY -> "لبدء النسخة التجريبية ($TRIAL_LIMIT طلباً) يلزم اتصال بالإنترنت لمرة واحدة."
                USED >= trialCap() -> "انتهت النسخة التجريبية (${trialCap()} طلباً). أرسل رقم الجهاز إلى شركة المسار الذهبي لتحصل على كود التفعيل."
                else -> "نسخة تجريبية: $USED من ${trialCap()} طلبات"
            }, fontWeight = FontWeight.Bold)
            if (!TRIAL_READY) Btn("🔄 إعادة المحاولة", Primary, Modifier.fillMaxWidth()) {
                scope.launch {
                    val ok = context.refreshTrial()
                    Toast.makeText(context, if (ok) "تم" else "تعذر الاتصال بالخادم", Toast.LENGTH_LONG).show()
                }
            }
            Text("رقم الجهاز: ${id}")
            Text("أعدت تثبيت التطبيق؟ أدخل كود التفعيل نفسه، فهو يعمل دائماً على هذا الجهاز. عدّاد التجربة لا يتصفّر بإعادة التثبيت.")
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
