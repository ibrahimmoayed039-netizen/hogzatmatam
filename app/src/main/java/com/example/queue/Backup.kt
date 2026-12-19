package com.example.queue

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// رموز الدخول لا تُحفظ في ملف النسخة
private suspend fun export(c: Context, uri: Uri) {
    val list = JSONArray()
    AppDb.get(c).dao().all().forEach {
        list.put(JSONObject().put("id", it.id).put("number", it.number).put("phone", it.phone)
            .put("people", it.people).put("family", it.family).put("status", it.status.name)
            .put("createdAt", it.createdAt).put("calledAt", it.calledAt ?: 0L).put("name", it.name).put("editCode", it.editCode).put("reservedFor", it.reservedFor))
    }
    val root = JSONObject().put("grace", GRACE_MINUTES).put("tickets", list).put("quick", QUICK_COUNTS).put("restaurant", RESTAURANT).put("msg", MSG_TEMPLATE)
        .put("license", c.licenseCode()).put("used", USED)
    c.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(root.toString().toByteArray()) }
}

private suspend fun restore(c: Context, uri: Uri) {
    val root = JSONObject(c.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
    val a = root.getJSONArray("tickets")
    // يُقرأ الملف كاملاً قبل حذف أي شيء
    val tickets = List(a.length()) { i ->
        val o = a.getJSONObject(i)
        Ticket(o.getLong("id"), o.getInt("number"), o.getString("phone"), o.getInt("people"),
            o.getBoolean("family"), Status.valueOf(o.getString("status")), o.getLong("createdAt"),
            o.getLong("calledAt").takeIf { it > 0 }, o.optString("name"), o.optString("editCode"), o.optLong("reservedFor", 0))
    }
    val grace = root.getInt("grace")
    val quick = root.optString("quick", QUICK_COUNTS)
    val restaurant = root.optString("restaurant", RESTAURANT)
    val msg = root.optString("msg", MSG_TEMPLATE)
    val db = AppDb.get(c)
    db.withTransaction {
        db.dao().clear()
        tickets.forEach { db.dao().insert(it) }
    }
    c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
        .putInt("grace", grace).putString("quick", quick).putString("restaurant", restaurant).putString("msg", msg).apply()
    GRACE_MINUTES = grace; QUICK_COUNTS = quick; RESTAURANT = restaurant; MSG_TEMPLATE = msg
    // الترخيص: يُقبل الكود فقط إن كان صالحاً لهذا الجهاز
    root.optString("license").takeIf { it.isNotEmpty() }?.let { c.activate(it) }
    c.mergeUsed(root.optInt("used", 0))
}

@Composable
fun BackupPanel(onRestored: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    fun run(done: String, work: suspend () -> Unit) {
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { work() } }
            if (result.isSuccess) onRestored()
            Toast.makeText(context, if (result.isSuccess) done else "فشلت العملية", Toast.LENGTH_LONG).show()
        }
    }
    val save = rememberLauncherForActivityResult(CreateDocument("application/json")) { uri ->
        if (uri != null) run("تم حفظ النسخة") { export(context, uri) }
    }
    val open = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) run("تمت الاستعادة") { restore(context, uri) }
    }
    Panel {
        Text("النسخ الاحتياطي")
        Btn("💾 حفظ نسخة احتياطية", Primary, Modifier.fillMaxWidth()) {
            save.launch("queue-backup-${System.currentTimeMillis()}.json")
        }
        Btn(if (confirm) "⚠️ ستُستبدل البيانات الحالية، اضغط للتأكيد" else "📂 استعادة نسخة",
            Gray, Modifier.fillMaxWidth()) {
            if (confirm) open.launch(arrayOf("*/*"))
            confirm = !confirm
        }
    }
}
