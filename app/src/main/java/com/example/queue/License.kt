package com.example.queue

import androidx.compose.material3.TextButton
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.*
import android.os.Build
import android.provider.MediaStore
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

// الكود الجوكر: تُحفظ بصمته فقط، ولا يُكتب الكود نفسه في أي ملف
private const val JOKER_HASH = "1047a12c053a7261b2893019538d8eef0606168c978cfde1c652775919ce9e16"
private const val JOKER_MARK = "joker"
private fun isJoker(code: String) = MessageDigest.getInstance("SHA-256").digest(code.toByteArray())
    .joinToString("") { "%02x".format(it) } == JOKER_HASH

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


// نسخة من الترخيص والعدّاد خارج بيانات التطبيق (مجلد التنزيلات) فتبقى بعد حذف التطبيق وإعادة تثبيته.
// تعمل على أندرويد 10 فما فوق دون أي صلاحيات، ولا تُقبل إلا إن صلح الكود لرقم هذا الجهاز.
private const val EXT_NAME = "queue_license"
private const val EXT_DIR = "Download/QueueApp"

private fun Context.saveExternal() {
    if (Build.VERSION.SDK_INT < 29) return
    try {
        val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var uri: android.net.Uri? = null
        contentResolver.query(col, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("$EXT_NAME%"),
            "${MediaStore.Downloads.DATE_MODIFIED} DESC")?.use {
            if (it.moveToFirst()) uri = ContentUris.withAppendedId(col, it.getLong(0))
        }
        val target = uri ?: contentResolver.insert(col, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$EXT_NAME.txt")
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, EXT_DIR)
        }) ?: return
        contentResolver.openOutputStream(target, "wt")?.use {
            it.write("${licenseCode().takeIf { it != JOKER_MARK }.orEmpty()}\n$USED\n${prefs().getLong("floor_start", 0)}\n${prefs().getString("floor_license", "")!!.takeIf { it != JOKER_MARK }.orEmpty()}".toByteArray())
        }
    } catch (e: Exception) {
    }
}

private fun Context.restoreExternal() {
    if (Build.VERSION.SDK_INT < 29) return
    try {
        val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val ids = mutableListOf<Long>()
        contentResolver.query(col, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("$EXT_NAME%"),
            "${MediaStore.Downloads.DATE_MODIFIED} DESC")?.use { while (it.moveToNext()) ids.add(it.getLong(0)) }
        for (id in ids) {
            val text = contentResolver.openInputStream(ContentUris.withAppendedId(col, id))
                ?.use { String(it.readBytes()) } ?: continue
            val lines = text.lines()
            val code = lines.getOrNull(0)?.filterNot { it.isWhitespace() } ?: ""
            val used = lines.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
            // تجربة الجهاز الفرعي: أقدم تاريخ بداية هو المعتمد
            val start = lines.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L
            val mine = prefs().getLong("floor_start", 0)
            if (start > 0 && (mine == 0L || start < mine)) prefs().edit().putLong("floor_start", start).apply()
            val floorCode = lines.getOrNull(3)?.trim() ?: ""
            if (floorCode.isNotEmpty() && verifyFloor(floorCode)) prefs().edit().putString("floor_license", floorCode).apply()
            if (used > USED) { USED = used; prefs().edit().putInt("used", used).apply() }
            if (!LICENSED && code.isNotEmpty() && verify(deviceId(this), code)) {
                prefs().edit().putString("license", code).apply()
                LICENSED = true
            }
        }
    } catch (e: Exception) {
    }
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
    LICENSED = prefs().getString("license", null)?.let { it == JOKER_MARK || verify(deviceId(this), it) } ?: false
    // بعد حذف التطبيق: استعد الترخيص والعدّاد من النسخة الخارجية
    if (!LICENSED || USED == 0 || !prefs().contains("floor_start")) restoreExternal()
    if (LICENSED || USED > 0) saveExternal()
}

fun Context.activate(code: String): Boolean {
    val clean = code.filterNot { it.isWhitespace() }
    val joker = isJoker(clean)
    if (!joker && !verify(deviceId(this), clean)) return false
    prefs().edit().putString("license", if (joker) JOKER_MARK else clean).apply()
    LICENSED = true
    saveExternal()
    return true
}

// الجهاز الفرعي: تجربة 3 أيام، ثم كود خاص به (توقيع "F:رقم الجهاز") لا يفتح نسخة الاستقبال
private const val FLOOR_TRIAL_MS = 3 * 24 * 60 * 60 * 1000L

private fun Context.verifyFloor(code: String) = verify("F:" + deviceId(this), code)

fun Context.floorLicensed(): Boolean = LICENSED || prefs().getString("floor_license", "")!!.let {
    it == JOKER_MARK || it.isNotEmpty() && verifyFloor(it)
}

fun Context.floorAllowed(): Boolean {
    if (floorLicensed()) return true
    val now = System.currentTimeMillis()
    var start = prefs().getLong("floor_start", 0)
    if (start == 0L) {
        start = now
        prefs().edit().putLong("floor_start", now).apply()
        saveExternal()
    }
    // أكبر وقت شوهد، حتى لا يُمدَّد الاختبار بإرجاع ساعة الهاتف
    val seen = maxOf(now, prefs().getLong("floor_seen", 0))
    prefs().edit().putLong("floor_seen", seen).apply()
    return seen - start < FLOOR_TRIAL_MS
}

fun Context.activateFloor(input: String): Boolean {
    val clean = input.filterNot { it.isWhitespace() }
    val joker = isJoker(clean)
    if (!joker && !verifyFloor(clean)) return false
    prefs().edit().putString("floor_license", if (joker) JOKER_MARK else clean).apply()
    saveExternal()
    return true
}

@Composable
fun FloorLock(onActivated: () -> Unit, onSwitch: () -> Unit) {
    val context = LocalContext.current
    val id = remember { "F:" + deviceId(context) }
    var code by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("انتهت تجربة الجهاز الفرعي (3 أيام)", fontWeight = FontWeight.Bold)
        Text("أرسل رقم الجهاز إلى شركة المسار الذهبي لتحصل على كود التفعيل:")
        Text(id)
        Btn("📋 نسخ", Gray, Modifier.fillMaxWidth()) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("device", id))
        }
        OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("كود التفعيل") })
        Btn("تفعيل", Primary, Modifier.fillMaxWidth()) {
            if (context.activateFloor(code)) onActivated()
            else Toast.makeText(context, "الكود غير صحيح لهذا الجهاز", Toast.LENGTH_LONG).show()
        }
        TextButton(onSwitch) { Text("هذا جهاز الاستقبال") }
    }
}

fun Context.licenseCode(): String = prefs().getString("license", "") ?: ""

// عند الاستعادة لا ينقص العدّاد أبداً (نسخة قديمة لا تعيد التجربة)
fun Context.mergeUsed(n: Int) {
    if (n > USED) { USED = n; prefs().edit().putInt("used", n).apply() }
}

fun Context.countRegistration() {
    USED++
    prefs().edit().putInt("used", USED).apply()
    if (!LICENSED) saveExternal()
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
