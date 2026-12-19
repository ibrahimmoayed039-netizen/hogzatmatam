package com.example.queue

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.security.MessageDigest
import java.util.Calendar

private fun Context.prefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)
private fun hash(pin: String) = MessageDigest.getInstance("SHA-256")
    .digest(pin.toByteArray()).joinToString("") { "%02x".format(it) }
private fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

// role: 0 غير مسجل، 1 موظف، 2 مدير
@Composable
fun Gate() {
    val context = LocalContext.current
    val prefs = remember {
        context.prefs().also {
            GRACE_MINUTES = it.getInt("grace", 5)
            QUICK_COUNTS = it.getString("quick", "1 2 4 6")!!
            RESTAURANT = it.getString("restaurant", DEFAULT_RESTAURANT)!!
            MSG_TEMPLATE = it.getString("msg", DEFAULT_MSG)!!
        }
    }
    var role by rememberSaveable { mutableIntStateOf(0) }
    var setup by remember { mutableStateOf(!prefs.contains("manager")) }
    var pin by remember { mutableStateOf("") }
    var staff by remember { mutableStateOf("") }
    if (role > 0) { App(manager = role == 2, logout = { role = 0 }); return }
    Column(Modifier.safeDrawingPadding().fillMaxWidth().verticalScroll(rememberScrollState())
        .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 600.dp).padding(16.dp)) {
        Panel {
            Text(if (setup) "أول تشغيل: أنشئ الرمزين (4 أرقام أو أكثر)" else "أدخل رمز الدخول")
            NumberField(pin, if (setup) "رمز المدير" else "PIN", true) { pin = it }
            if (setup) NumberField(staff, "رمز الموظف", true) { staff = it }
            Btn(if (setup) "حفظ" else "دخول", Primary, Modifier.fillMaxWidth()) {
                if (setup) {
                    if (pin.length >= 4 && staff.length >= 4 && pin != staff) {
                        prefs.edit().putString("manager", hash(pin)).putString("staff", hash(staff)).apply()
                        setup = false; pin = ""
                    } else context.toast("رمزان مختلفان من 4 أرقام على الأقل")
                } else {
                    role = when (hash(pin)) {
                        prefs.getString("manager", null) -> 2
                        prefs.getString("staff", null) -> 1
                        else -> 0.also { context.toast("رمز خاطئ") }
                    }
                    pin = ""
                }
            }
        }
    }
}

@Composable
fun Admin(vm: QueueViewModel) {
    val context = LocalContext.current
    val flow = remember {
        vm.since(Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }.timeInMillis)
    }
    val today by flow.collectAsStateWithLifecycle(emptyList())
    var grace by remember { mutableStateOf("$GRACE_MINUTES") }
    var restaurant by remember { mutableStateOf(RESTAURANT) }
    var quick by remember { mutableStateOf(QUICK_COUNTS) }
    var msg by remember { mutableStateOf(MSG_TEMPLATE) }
    val pickLogo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) context.toast(if (context.saveLogo(uri)) "تم حفظ الشعار" else "تعذر قراءة الصورة")
    }
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) context.toast(if (context.saveCover(uri)) "تم حفظ صورة الواجهة" else "تعذر قراءة الصورة")
    }
    var managerPin by remember { mutableStateOf("") }
    var staffPin by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 600.dp).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Panel {
            Text("تقرير اليوم")
            Text("المسجلون: ${today.size}  •  الأفراد: ${today.sumOf { it.people }}")
            Text("دخلوا: ${today.count { it.status == Status.SEATED }}  •  ألغوا أو لم يحضروا: ${today.count { it.status == Status.CANCELLED }}")
        }
        LicensePanel()
        BackupPanel { grace = "$GRACE_MINUTES"; quick = QUICK_COUNTS; restaurant = RESTAURANT; msg = MSG_TEMPLATE }
        Panel {
            Text("لون هوية المطعم (العنوان والأزرار والشاشة الافتتاحية)")
            BrandChoices.chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { c ->
                        Box(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(12.dp)).background(c)
                            .clickable {
                                BRAND = c
                                context.prefs().edit().putInt("brand", c.toArgb()).apply()
                            }, contentAlignment = Alignment.Center) {
                            if (BRAND == c) Text("✓", color = Color.White, fontSize = 22.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
        Panel {
            Text("شعار المطعم (يظهر في الشاشة الافتتاحية)")
            LOGO?.let { Image(it, null, Modifier.size(110.dp).clip(CircleShape).align(Alignment.CenterHorizontally), contentScale = ContentScale.Crop) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("🖼️ اختيار الشعار", Primary, Modifier.weight(1f)) { pickLogo.launch("image/*") }
                if (LOGO != null) Btn("حذف الشعار", Gray, Modifier.weight(1f)) { context.removeLogo() }
            }
        }
        Panel {
            Text("صورة الواجهة الكاملة (خلفية الشاشة الافتتاحية)")
            COVER?.let { Image(it, null, Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("🖼️ اختيار صورة الواجهة", Primary, Modifier.weight(1f)) { pickCover.launch("image/*") }
                if (COVER != null) Btn("حذف الصورة", Gray, Modifier.weight(1f)) { context.removeCover() }
            }
        }
        Panel {
            Text("أزرار عدد الأفراد (افصل بينها بمسافة)")
            OutlinedTextField(quick, { quick = it }, Modifier.fillMaxWidth(), singleLine = true)
            Btn("حفظ الأزرار", Primary, Modifier.fillMaxWidth()) {
                val counts = parseCounts(quick)
                if (counts.isEmpty()) context.toast("أدخل أرقاماً من 1 إلى 30")
                else {
                    QUICK_COUNTS = counts.joinToString(" ")
                    quick = QUICK_COUNTS
                    context.prefs().edit().putString("quick", QUICK_COUNTS).apply()
                    context.toast("تم الحفظ")
                }
            }
        }
        Panel {
            Text("نص الرسالة المرسلة (واتساب وSMS)")
            Text("المتغيرات: {المطعم} {الرقم} {المهلة} {الاسم}", fontSize = 12.sp)
            OutlinedTextField(msg, { msg = it.take(500) }, Modifier.fillMaxWidth(), minLines = 4)
            Text("معاينة:", fontWeight = FontWeight.Bold)
            Text(buildMessage(msg, restaurant, 12, "أحمد"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("حفظ الرسالة", Primary, Modifier.weight(1f)) {
                    if (!msg.contains("{الرقم}")) context.toast("يجب أن يحتوي النص على {الرقم}")
                    else {
                        MSG_TEMPLATE = msg.trim()
                        context.prefs().edit().putString("msg", MSG_TEMPLATE).apply()
                        context.toast("تم الحفظ")
                    }
                }
                Btn("استرجاع الافتراضي", Gray, Modifier.weight(1f)) {
                    msg = DEFAULT_MSG; MSG_TEMPLATE = DEFAULT_MSG
                    context.prefs().edit().putString("msg", DEFAULT_MSG).apply()
                }
            }
        }
        Panel {
            Text("الإعدادات")
            OutlinedTextField(restaurant, { restaurant = it.take(40) }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("اسم المطعم (يظهر في العنوان ورسالة الترحيب)") })
            NumberField(grace, "مهلة الحضور بالدقائق") { grace = it }
            NumberField(managerPin, "رمز مدير جديد (اختياري)", true) { managerPin = it }
            NumberField(staffPin, "رمز موظف جديد (اختياري)", true) { staffPin = it }
            Btn("حفظ الإعدادات", Primary, Modifier.fillMaxWidth()) {
                val p = context.prefs()
                val m = if (managerPin.isEmpty()) p.getString("manager", "") else hash(managerPin)
                val s = if (staffPin.isEmpty()) p.getString("staff", "") else hash(staffPin)
                val minutes = grace.toIntOrNull() ?: 0
                val shortPin = listOf(managerPin, staffPin).any { it.isNotEmpty() && it.length < 4 }
                if (minutes !in 1..60 || shortPin || m == s) context.toast("تحقق من القيم")
                else {
                    RESTAURANT = restaurant.trim()
                    p.edit().putInt("grace", minutes).putString("restaurant", RESTAURANT)
                        .putString("manager", m).putString("staff", s).apply()
                    GRACE_MINUTES = minutes
                    managerPin = ""; staffPin = ""
                    context.toast("تم الحفظ")
                }
            }
        }
    }
}
