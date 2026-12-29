package com.example.queue

import android.app.Application
import android.content.Context
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import android.content.res.Configuration
import android.os.Bundle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.widget.Toast
import java.util.Locale
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class QueueViewModel(app: Application) : AndroidViewModel(app) {
    private val dao = AppDb.get(app).dao()
    val tickets = dao.active()
    val reserved = dao.reserved()
    fun since(time: Long) = dao.since(time)
    fun register(phone: String, people: Int, family: Boolean, name: String, done: (Ticket) -> Unit) =
        viewModelScope.launch {
            // التجربة المجانية: بعد TRIAL_LIMIT طلبات لا يُسجَّل شيء قبل التفعيل
            if (!LICENSED && USED >= TRIAL_LIMIT) return@launch
            val t = dao.register(phone, people, family, name)
            getApplication<Application>().countRegistration()
            done(t)
        }
    fun reserve(phone: String, people: Int, family: Boolean, name: String, at: Long, done: (Ticket) -> Unit) =
        viewModelScope.launch {
            if (!LICENSED && USED >= TRIAL_LIMIT) return@launch
            val t = dao.reserve(phone, people, family, name, at)
            getApplication<Application>().countRegistration()
            done(t)
        }
    // يفعّل الحجوزات التي حان وقتها، أو حجزاً بعينه فوراً
    fun activateDue() = viewModelScope.launch { dao.activateDue(System.currentTimeMillis()) }
    fun activateNow(t: Ticket) = viewModelScope.launch { dao.activate(t.id) }
    // آخر 10 حالات سابقة للتذاكر، لزر التراجع
    private val history = mutableStateListOf<Ticket>()
    val canUndo get() = history.isNotEmpty()
    val lastNumber get() = history.lastOrNull()?.number
    fun update(t: Ticket) = viewModelScope.launch {
        dao.byId(t.id)?.let { history.add(it); if (history.size > 10) history.removeAt(0) }
        dao.update(t)
    }
    // يعيد التذكرة الأخيرة المتغيرة إلى حالتها السابقة
    fun undo() = viewModelScope.launch {
        val prev = history.removeLastOrNull() ?: return@launch
        dao.update(prev)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        NIGHT = prefs.getBoolean("night", false)
        FONT = prefs.getFloat("font", 1f)
        RESTAURANT = prefs.getString("restaurant", DEFAULT_RESTAURANT) ?: DEFAULT_RESTAURANT
        MSG_TEMPLATE = prefs.getString("msg", DEFAULT_MSG) ?: DEFAULT_MSG
        loadLogo()
        loadLicense()
        BRAND = Color(prefs.getInt("brand", DefaultBrand.toArgb()))
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                // ألوان أشرطة النظام تتبع الوضع
                LaunchedEffect(NIGHT) {
                    val clear = android.graphics.Color.TRANSPARENT
                    val style = if (NIGHT) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                    enableEdgeToEdge(style, style)
                }
                val colors = if (NIGHT) darkColorScheme(primary = Color(0xFF93C5FD), secondaryContainer = Color(0xFF334155), background = Color(0xFF0F172A),
                    surface = Color(0xFF1E293B)) else lightColorScheme(primary = Primary, secondaryContainer = Color(0xFFEDE9FE), background = Color(0xFFEDE4FF),
                    surface = Color(0xFFF8F3FF))
                // تكبير الخط فوق إعداد الهاتف نفسه
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * FONT)) {
                    MaterialTheme(colorScheme = colors) {
                        var splash by rememberSaveable { mutableStateOf(true) }
                        // خلفية متدرجة نهاراً، وداكنة ثابتة ليلاً
                        val back = if (NIGHT) listOf(colors.background, colors.background)
                            else listOf(Color(0xFFE4D7FF), Color(0xFFFCE0EC))
                        Surface(Modifier.fillMaxSize().background(Brush.verticalGradient(back)),
                            color = Color.Transparent, contentColor = colors.onBackground) {
                            var chosen by rememberSaveable { mutableStateOf(false) }
                            if (splash) Splash { splash = false } else if (!chosen) ModePicker { chosen = true } else Gate()
                        }
                    }
                }
            }
        }
    }
}

// يحول الأرقام العربية إلى إنجليزية ويحذف غيرها
private fun digits(s: String) = s.mapNotNull { it.digitToIntOrNull() }.joinToString("")

var NIGHT by mutableStateOf(false)
var FONT by mutableStateOf(1f)
var RESTAURANT by mutableStateOf(DEFAULT_RESTAURANT)
// لون هوية المطعم: يختاره المدير ويحل محل الكحلي في العنوان والأزرار والشاشة الافتتاحية
val DefaultBrand = Color(0xFF5B21B6)
var BRAND by mutableStateOf(DefaultBrand)
// الوضع الليلي يبقى كحلياً ما دام المدير لم يختر لوناً آخر
val Primary get() = if (NIGHT && BRAND == DefaultBrand) Color(0xFF1E3A5F) else BRAND
val BrandChoices = listOf(
    DefaultBrand, Color(0xFF1E3A5F), Color(0xFF1D4ED8), Color(0xFF9D174D),
    Color(0xFFB91C1C), Color(0xFFC2410C), Color(0xFF92400E), Color(0xFF1F2937))
private val Teal = Color(0xFF0F766E)
// طرف التدرج في العنوان والشاشة الافتتاحية: وردي نهاراً
private val GradientEnd get() = if (NIGHT) Teal else Color(0xFFBE185D)
private val Green = Color(0xFF15803D)
val Gray = Color(0xFF475569)
// ألوان النصوص: أفتح في الوضع الليلي حتى تبقى مقروءة
private val Accent get() = if (NIGHT) Color(0xFF93C5FD) else Primary
private val Muted get() = if (NIGHT) Color(0xFFCBD5E1) else Gray
private val Round = RoundedCornerShape(14.dp)
private fun shade(c: Color) = Color(c.red * .65f, c.green * .65f, c.blue * .65f)

// شاشة افتتاحية باسم المطعم عند فتح البرنامج (تُغلق تلقائياً أو بلمسة)
@Composable
fun Splash(done: () -> Unit) {
    val alpha = remember { Animatable(0f) }
    val scale = remember { Animatable(0.85f) }
    LaunchedEffect(Unit) {
        launch { scale.animateTo(1f, tween(900)) }
        alpha.animateTo(1f, tween(800))
        delay(1700)
        alpha.animateTo(0f, tween(400))
        done()
    }
    val name = RESTAURANT.trim().ifEmpty { "طابور المطعم" }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Primary, GradientEnd)))
        .clickable(indication = null, interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }) { done() },
        contentAlignment = Alignment.Center) {
        // صورة الواجهة الكاملة (إن وُجدت) تملأ الشاشة، مع طبقة داكنة خفيفة ليبقى النص مقروءاً
        COVER?.let { cover ->
            Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .35f)))
        }
        Column(Modifier.padding(32.dp).graphicsLayer { this.alpha = alpha.value; scaleX = scale.value; scaleY = scale.value },
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(170.dp).clip(CircleShape).background(Color.White.copy(alpha = .15f)), contentAlignment = Alignment.Center) {
                Box(Modifier.size(150.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                    val logo = LOGO
                    // Crop: الصورة تملأ الدائرة كاملة (تُقص من الأطراف) فلا تظهر طولية أو بحواف بيضاء
                    if (logo != null) Image(logo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Text("🍽️", fontSize = 64.sp)
                }
            }
            Spacer(Modifier.height(28.dp))
            Text("أهلاً بكم في", color = Color.White.copy(alpha = .8f), fontSize = 18.sp)
            Spacer(Modifier.height(6.dp))
            Text(name, color = Color.White, fontSize = 38.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            Box(Modifier.width(72.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = .6f)))
            Spacer(Modifier.height(18.dp))
            Text("نظام إدارة طابور الانتظار", color = Color.White.copy(alpha = .75f), fontSize = 15.sp)
            Spacer(Modifier.height(28.dp))
            Text("تم بواسطة ابراهيم مؤيد عطارباشي", color = Color.White.copy(alpha = .85f), fontSize = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            Text("شركة المسار الذهبي", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        }
    }
}

// وقت التسجيل بصيغة 7:45 م، ومدة الانتظار منذ التسجيل
private fun clock(ms: Long): String {
    val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    val h = c.get(java.util.Calendar.HOUR).let { if (it == 0) 12 else it }
    val ampm = if (c.get(java.util.Calendar.AM_PM) == java.util.Calendar.AM) "ص" else "م"
    return "%d:%02d %s".format(Locale.US, h, c.get(java.util.Calendar.MINUTE), ampm)
}

private fun waited(ms: Long): String {
    val m = (ms / 60_000).toInt().coerceAtLeast(0)
    return when {
        m < 1 -> "الآن"
        m < 60 -> "منذ $m د"
        else -> "منذ ${m / 60} س ${m % 60} د"
    }
}

// زر مجسم: طبقة داكنة أسفل الوجه مع ظل
@Composable
fun Btn(text: String, color: Color, modifier: Modifier = Modifier, enabled: Boolean = true, small: Boolean = false, onClick: () -> Unit) {
    val c = if (enabled) color else Color.LightGray
    Box(modifier.shadow(2.dp, Round).clip(Round).background(shade(c)).padding(bottom = 2.dp)) {
        Box(Modifier.fillMaxWidth().clip(Round)
            .background(Brush.verticalGradient(listOf(c.copy(alpha = .92f), c)))
            .clickable(enabled = enabled, onClick = onClick).padding(vertical = if (small) 7.dp else 12.dp),
            contentAlignment = Alignment.Center) {
            Text(text, color = Color.White, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                fontSize = if (small) 13.sp else androidx.compose.ui.unit.TextUnit.Unspecified)
        }
    }
}

@Composable
fun Panel(color: Color = MaterialTheme.colorScheme.surface, small: Boolean = false, content: @Composable ColumnScope.() -> Unit) =
    ElevatedCard(Modifier.fillMaxWidth(), shape = Round,
        elevation = CardDefaults.elevatedCardElevation(8.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = color)) {
        Column(Modifier.padding(if (small) 10.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if (small) 6.dp else 12.dp), content = content)
    }

@Composable
fun App(manager: Boolean, logout: () -> Unit, vm: QueueViewModel = viewModel()) {
    val flow = remember { vm.tickets }
    val list by flow.collectAsStateWithLifecycle(emptyList())
    val reserved by remember { vm.reserved }.collectAsStateWithLifecycle(emptyList())
    // عند حلول وقت الحجز يدخل الطابور أولاً (يعمل والتطبيق مفتوح)
    LaunchedEffect(Unit) { while (true) { vm.activateDue(); delay(5000) } }
    val start = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
    // الجهاز الفرعي يفتح على تبويب الطاولات مباشرة
    var tab by rememberSaveable { mutableIntStateOf(if (start.getBoolean("floorMode", false)) 4 else 0) }
    // النطق من أي تبويب عند نداء زبون جديد
    val speak = rememberSpeaker()
    val latest = list.filter { it.status == Status.CALLED }.maxByOrNull { it.calledAt ?: 0 }
    LaunchedEffect(latest?.calledAt) {
        if (latest != null && System.currentTimeMillis() - (latest.calledAt ?: 0) < 10_000) speak(latest)
    }
    ExpiryAlert(list)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { Hall.load(ctx); if (!ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getBoolean("floorMode", false)) Hall.start(ctx) }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33)
            (ctx as? android.app.Activity)?.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        val service = android.content.Intent(ctx, AlertService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(service) else ctx.startService(service)
    }
    TableAlert(vm, list)
    // الجهاز الفرعي: الطاولات فقط بلا تبويبات
    if (ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getBoolean("floorMode", false)) {
        Column(Modifier.safeDrawingPadding()) {
            TextButton(logout) { Text("خروج") }
            Tables(manager = false)
        }
        return
    }
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                listOf("📝" to "تسجيل", "👥" to "الطابور", "🗓" to "الحجوزات", "📺" to "العرض", "🍽" to "الطاولات", "⚙️" to "المدير").take(if (manager) 6 else 5).forEachIndexed { i, item ->
                    NavigationBarItem(tab == i, { tab = i }, icon = {
                            // عدد الحجوزات شارة فوق الأيقونة حتى لا يلتف اسم التبويب
                            if (i == 2 && reserved.isNotEmpty())
                                BadgedBox(badge = { Badge { Text("${reserved.size}") } }) { Text(item.first, fontSize = 22.sp) }
                            else Text(item.first, fontSize = 22.sp)
                        },
                        label = { Text(item.second, maxLines = 1) })
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad)) {
            Header(list, logout, compact = tab == 4)
            when (tab) {
                0 -> Register(vm, list)
                1 -> Queue(vm, list)
                2 -> Reservations(vm, reserved)
                3 -> Display(list, speak)
                4 -> Tables(manager)
                else -> Admin(vm)
            }
        }
    }
}

// في الوضع الأفقي يصبح العنوان سطراً واحداً حتى لا يأكل الشاشة
@Composable
fun Header(list: List<Ticket>, logout: () -> Unit, compact: Boolean = false) {
    val context = LocalContext.current
    val toggle = {
        NIGHT = !NIGHT
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("night", NIGHT).apply()
    }
    // عادي ← كبير ← أكبر ← عادي
    val zoom = {
        FONT = when { FONT < 1.1f -> 1.2f; FONT < 1.3f -> 1.4f; else -> 1f }
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putFloat("font", FONT).apply()
    }
    val size = when { FONT < 1.1f -> "عادي"; FONT < 1.3f -> "كبير"; else -> "أكبر" }
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val counts = "بالانتظار: ${list.count { it.status == Status.WAITING }}   •   تم نداؤهم: ${list.count { it.status == Status.CALLED }}"
    val box = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = if (wide) 4.dp else 12.dp)
        .shadow(10.dp, Round).clip(Round).background(Brush.horizontalGradient(listOf(Primary, GradientEnd)))
    if (compact) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(Round)
        .background(Brush.horizontalGradient(listOf(Primary, GradientEnd))).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(RESTAURANT.ifBlank { "طابور المطعم" }, Modifier.weight(1f), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        TextButton(zoom) { Text("🔠") }
        TextButton(toggle) { Text(if (NIGHT) "☀️" else "🌙") }
        TextButton(logout) { Text("🔒") }
    } else if (wide) Row(box.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(RESTAURANT.ifBlank { "طابور المطعم" }, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(counts, color = Color.White)
        Row {
            TextButton(zoom) { Text("🔠 $size", color = Color.White) }
            TextButton(toggle) { Text(if (NIGHT) "☀️" else "🌙") }
            TextButton(logout) { Text("🔒 خروج", color = Color.White) }
        }
    } else Column(box.padding(18.dp)) {
        Text(RESTAURANT.ifBlank { "طابور المطعم" }, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(counts, color = Color.White)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(logout) { Text("🔒 تسجيل الخروج", color = Color.White) }
            TextButton(toggle) { Text(if (NIGHT) "☀️ نهاري" else "🌙 ليلي", color = Color.White) }
            TextButton(zoom) { Text("🔠 $size", color = Color.White) }
        }
    }
}

@Composable
fun NumberField(value: String, label: String, secret: Boolean = false, onChange: (String) -> Unit) =
    OutlinedTextField(value, { onChange(digits(it)) }, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, shape = Round,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))

@Composable
fun TypeChips(family: Boolean, onChange: (Boolean) -> Unit) = Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Btn("👨‍👩‍👧 عائلة", if (family) Green else Gray, Modifier.weight(1f)) { onChange(true) }
    Btn("🧑 شباب", if (!family) Green else Gray, Modifier.weight(1f)) { onChange(false) }
}

// فئة الطاولة: مقعدان، 4، 6، أو أكثر
private fun tableSize(people: Int) = when {
    people <= 2 -> 2
    people <= 4 -> 4
    people <= 6 -> 6
    else -> 7
}

@Composable
fun Register(vm: QueueViewModel, list: List<Ticket>) {
    val reserved by remember { vm.reserved }.collectAsStateWithLifecycle(emptyList())
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    var people by rememberSaveable { mutableStateOf("") }
    var family by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var reserve by rememberSaveable { mutableStateOf(false) }
    var at by rememberSaveable { mutableStateOf(0L) }
    val blocked = !LICENSED && USED >= TRIAL_LIMIT
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 600.dp).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (blocked) LicensePanel()
        Panel {
            if (!LICENSED && !blocked) Text("نسخة تجريبية: $USED من $TRIAL_LIMIT طلبات", color = Muted)
            OutlinedTextField(name, { name = it.take(30) }, Modifier.fillMaxWidth(),
                label = { Text("اسم الزبون (اختياري)") }, singleLine = true, shape = Round)
            NumberField(phone, "رقم الهاتف (اختياري)") { phone = it }
            NumberField(people, "عدد الأفراد") { people = it }
            parseCounts(QUICK_COUNTS).chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { n ->
                        Btn("$n", if (people == "$n") Green else Gray, Modifier.weight(1f)) { people = "$n" }
                    }
                }
            }
            TypeChips(family) { family = it }
            // حجز بوقت محدد: يدخل الطابور أولاً عند حلول وقته
            Btn(if (reserve) "🗓 حجز بوقت محدد ✓" else "🗓 حجز بوقت محدد", if (reserve) Green else Gray, Modifier.fillMaxWidth()) {
                reserve = !reserve; if (!reserve) at = 0L
            }
            if (reserve) {
                Btn(if (at > 0) "🕒 ${reservedText(at)}" else "🕒 اختر وقت الحجز", Primary, Modifier.fillMaxWidth()) {
                    pickTime(context) { at = it }
                }
            }
            val count = people.toIntOrNull() ?: 0
            val existing = if (phone.isEmpty()) null else list.firstOrNull { intl(it.phone) == intl(phone) }
            val phoneOk = phone.isEmpty() || phone.length >= 8
            if (existing != null) Text(
                "⚠️ الرقم مسجل في الطابور بالدور ${existing.number}",
                color = Accent, fontWeight = FontWeight.Bold)
            // المنتظرون في نفس القسم ويحتاجون نفس حجم الطاولة
            val ahead = list.count { it.status == Status.WAITING && it.family == family &&
                tableSize(it.people) == tableSize(count) }
            if (!reserve && count in 1..30) waitFor(list, reserved, null, count, family)?.let {
                Text(if (it == 0) "🍽 توجد طاولة الآن" else "🕒 الانتظار المتوقع: نحو $it دقيقة",
                    Modifier.fillMaxWidth(), fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            }
            if (!reserve && count in 1..30) Text("⏳ قبلك: $ahead", Modifier.fillMaxWidth(),
                color = Accent, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Btn(if (reserve) "✓ حجز" else "✓ تسجيل", Teal, Modifier.fillMaxWidth(),
                !busy && !blocked && existing == null && phoneOk && count in 1..30 &&
                    (!reserve || at > System.currentTimeMillis())) {
                busy = true
                if (reserve) vm.reserve(phone, count, family, name.trim(), at) {
                    Toast.makeText(context, "تم الحجز: ${reservedText(at)}", Toast.LENGTH_LONG).show()
                    name = ""; phone = ""; people = ""; busy = false; at = 0L; reserve = false
                } else vm.register(phone, count, family, name.trim()) {
                    Toast.makeText(context, "تم التسجيل، رقم الدور ${it.number}، قبلك: $ahead", Toast.LENGTH_LONG).show()
                    name = ""; phone = ""; people = ""; busy = false
                }
            }
            // زبون حاضر: يكفي عدد المقاعد، ثم تُختار له الطاولة مباشرة
            if (!reserve) Btn("⚡ دخول سريع", Green, Modifier.fillMaxWidth(),
                !busy && !blocked && existing == null && phoneOk && count in 1..30) {
                busy = true
                vm.register(phone, count, family, name.trim()) {
                    if (Hall.config.isEmpty()) vm.update(it.copy(status = Status.SEATED)) else Hall.seating = it
                    name = ""; phone = ""; people = ""; busy = false
                }
            }
        }
    }
}

private const val OLD_TICKET = 4 * 60 * 60 * 1000L

@Composable
fun Queue(vm: QueueViewModel, list: List<Ticket>) {
    val reserved by remember { vm.reserved }.collectAsStateWithLifecycle(emptyList())
    val context = LocalContext.current
    var seats by rememberSaveable { mutableStateOf("") }
    var family by rememberSaveable { mutableStateOf(true) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) { delay(1000); value = System.currentTimeMillis() }
    }
    // الطاولة المحددة لهذا الدور (إن وُجدت)، وتحريرها إذا أُلغي الدور أو تأخر
    fun tableOf(t: Ticket) = Hall.coming.entries.firstOrNull { it.value == t.number }?.key
    fun release(t: Ticket) { tableOf(t)?.let { Hall.mark(context, it, false) } }
    // دور مضى عليه أكثر من 4 ساعات؛ لا يُلغى إلا بتأكيد
    val old = list.filter { now - maxOf(it.createdAt, it.reservedFor) > OLD_TICKET }
    var clearOld by remember { mutableStateOf(false) }
    if (clearOld && old.isNotEmpty()) AlertDialog(
        onDismissRequest = { clearOld = false },
        title = { Text("إلغاء الأدوار القديمة؟") },
        text = { Text("سيتم إلغاء الأدوار: " + old.joinToString("، ") { "${it.number}" }) },
        confirmButton = { TextButton({
            old.forEach { release(it); Hall.unbook(context, it.id); vm.update(it.copy(status = Status.CANCELLED)) }
            clearOld = false
        }) { Text("إلغاؤها") } },
        dismissButton = { TextButton({ clearOld = false }) { Text("رجوع") } })
    val free = seats.toIntOrNull()
    val section = list.filter { it.family == family }
    val shown = if (free == null) section else
        section.filter { it.status == Status.WAITING && it.people <= free }
    // تعديل عدد الأفراد مباشرة دون رمز
    var editing by remember { mutableStateOf<Ticket?>(null) }
    editing?.let { t ->
        var count by remember(t.id) { mutableStateOf("") }
        val n = count.toIntOrNull() ?: 0
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("تعديل عدد الدور ${t.number}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("العدد الحالي: ${t.people}")
                    NumberField(count, "العدد الجديد (1 - 30)") { count = it.take(2) }
                }
            },
            confirmButton = {
                TextButton({
                    // النسخة الأحدث من التذكرة حتى لا تضيع حالة تغيّرت أثناء فتح النافذة
                    list.firstOrNull { it.id == t.id }?.let { vm.update(it.copy(people = n)) }
                    editing = null
                }, enabled = n in 1..30) { Text("حفظ") }
            },
            dismissButton = { TextButton({ editing = null }) { Text("إلغاء") } })
    }
    var picked by remember { mutableStateOf<Pair<String, Int>?>(null) } // طاولة فارغة ضُغط عليها: (طاولة، كراسي)
    picked?.let { (key, chairs) ->
        val (f, table) = key.split("-")
        // أول منتظر يناسبها في القسم المعروض، بشرط أن تبقى الطاولة فارغة
        val next = if (Hall.free(1, family).none { it.first == key }) null else
            list.firstOrNull { it.family == family && it.status == Status.WAITING && it.people <= chairs && it.number !in Hall.coming.values }
        fun call(send: (Ticket) -> Unit) {
            next?.let {
                val called = it.copy(status = Status.CALLED, calledAt = System.currentTimeMillis())
                vm.update(called)
                Hall.assign(context, key, it.number)
                send(called)
            }
            seats = ""
            picked = null
        }
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text("الطابق $f · طاولة ${Hall.num(key)} ($chairs كراسي)") },
            text = {
                Text(if (next == null) "لا يوجد منتظر يناسبها"
                    else "التالي: دور ${next.number} ${next.name} (${next.people} أفراد)")
            },
            confirmButton = {
                if (next != null) Row {
                    TextButton({ call {} }) { Text("📢 نادِه") }
                    if (next.phone.isNotEmpty()) {
                        TextButton({ call { context.whatsapp(it) } }) { Text("واتساب") }
                        TextButton({ call { context.sms(it) } }) { Text("SMS") }
                    }
                }
            },
            dismissButton = { TextButton({ picked = null }) { Text("إلغاء") } })
    }
    LazyVerticalGrid(GridCells.Adaptive(340.dp), contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (old.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Btn("⚠️ ${old.size} أدوار قديمة · إلغاؤها", Color(0xFFB45309), Modifier.fillMaxWidth()) { clearOld = true }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to "👨‍👩‍👧 العوائل", false to "🧑 الشباب").forEach { (type, name) ->
                    Btn("$name (${list.count { it.family == type }})", if (family == type) Green else Gray,
                        Modifier.weight(1f)) { family = type }
                }
            }
        }
        if (vm.canUndo) item(span = { GridItemSpan(maxLineSpan) }) {
            Btn("↩️ تراجع عن آخر تغيير (رقم ${vm.lastNumber})", Color(0xFFB45309), Modifier.fillMaxWidth()) { vm.undo() }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Panel {
                NumberField(seats, "طاولة فرغت؟ أدخل عدد مقاعدها") { seats = it }
            }
        }
        // مربع صغير بالطاولات الفارغة المناسبة للقسم المختار؛ الضغط على طاولة يقترح أول منتظر يناسبها
        if (Hall.config.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            now.let { } // يتحدّث مع الوقت لأن الحجز القريب يُخرج الطاولة من الفارغة
            val empty = Hall.free(1, family).sortedBy { (key, _) -> key.split("-").let { it[0].toInt() * 1000 + it[1].toInt() } }
            val floors = Hall.config.count { it == ';' }
            Panel(small = true) {
                Text("🟢 الطاولات الفارغة (${empty.size})", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                if (empty.isEmpty()) Text("لا توجد طاولة فارغة", color = Muted, fontSize = 13.sp)
                else Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    empty.forEach { (key, chairs) ->
                        val (f, t) = key.split("-")
                        Column(Modifier.clip(Round).background(Green).clickable { picked = key to chairs }
                            .padding(horizontal = 10.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (floors > 1) "ط$f · ${Hall.num(key)}" else "${Hall.num(key)}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text("$chairs كراسي", color = Color.White, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
        if (shown.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text("لا يوجد منتظرون", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
        items(shown, key = { it.id }) { t ->
            // أخضر، ثم برتقالي في آخر دقيقتين، ثم أحمر
            val remaining = t.calledAt?.let { it + GRACE_MINUTES * 60_000 - now }
            val cardColor = when {
                t.status != Status.CALLED || remaining == null -> MaterialTheme.colorScheme.surface
                remaining <= 0 -> Color(if (NIGHT) 0xFF7F1D1D else 0xFFFCA5A5)
                remaining <= 120_000 -> Color(if (NIGHT) 0xFF7C2D12 else 0xFFFED7AA)
                else -> Color(if (NIGHT) 0xFF14532D else 0xFFBBF7D0)
            }
            Panel(cardColor, small = true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(44.dp).shadow(6.dp, CircleShape).clip(CircleShape)
                        .background(if (t.status == Status.CALLED) Green else Primary),
                        contentAlignment = Alignment.Center) {
                        Text("${t.number}", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    }
                    Column {
                        if (t.name.isNotEmpty()) Text(t.name, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("${t.people} أفراد • ${if (t.family) "عائلة" else "شباب"}", fontWeight = FontWeight.Bold)
                        if (t.phone.isNotEmpty()) Text(t.phone, color = Muted, fontSize = 13.sp)
                        tableOf(t)?.let { Text("🪑 طاولة ${Hall.num(it)} · الطابق ${it.substringBefore("-")}", color = Accent, fontWeight = FontWeight.Bold) }
                        if (t.reservedFor > 0) Text("🗓 حجز ${reservedText(t.reservedFor)}", color = Accent, fontWeight = FontWeight.Bold)
                        Text("🕒 سُجّل ${clock(t.createdAt)} • ${waited(now - t.createdAt)}", color = Muted, fontSize = 12.sp)
                        if (now - maxOf(t.createdAt, t.reservedFor) > OLD_TICKET) Text("⚠️ دور قديم", color = Color(0xFFF59E0B), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        t.calledAt?.let {
                            val left = (it + GRACE_MINUTES * 60_000 - now) / 1000
                            Text(if (left > 0) "⏱ %d:%02d".format(left / 60, left % 60) else "انتهت المهلة", color = Accent)
                        }
                    }
                }
                // وقت الانتظار المتوقع، مقرّباً لأعلى خمس دقائق، وإرساله لا يغيّر حالة الدور
                if (t.status == Status.WAITING) waitFor(list, reserved, t.id, t.people, t.family)?.let {
                    val minutes = (it + 4) / 5 * 5
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (minutes == 0) "⏳ متاحة الآن" else "⏳ نحو $minutes د", Modifier.weight(1.2f), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        if (t.phone.isNotEmpty()) {
                            Btn("📩 واتساب", Green, Modifier.weight(1f), small = true) { context.sendWait(t, minutes, true) }
                            Btn("📩 SMS", Teal, Modifier.weight(1f), small = true) { context.sendWait(t, minutes, false) }
                        }
                    }
                }
                fun call(send: () -> Unit) {
                    if (t.status == Status.WAITING)
                        vm.update(t.copy(status = Status.CALLED, calledAt = System.currentTimeMillis()))
                    seats = ""
                    send()
                }
                val called = t.calledAt
                if (called != null && now >= called + GRACE_MINUTES * 60_000) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Btn("🔁 إعادة النداء", Teal, Modifier.weight(1f), small = true) {
                            vm.update(t.copy(calledAt = System.currentTimeMillis()))
                        }
                        // يعود للانتظار في آخر الطابور بنفس رقمه
                        Btn("⏬ تأخير الدور", Gray, Modifier.weight(1f), small = true) {
                            release(t)
                            vm.update(t.copy(status = Status.WAITING, calledAt = null, reservedFor = 0,
                                createdAt = System.currentTimeMillis()))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (t.phone.isNotEmpty()) {
                        Btn("واتساب", Green, Modifier.weight(1f), small = true) { call { context.whatsapp(t) } }
                        Btn("SMS", Teal, Modifier.weight(1f), small = true) { call { context.sms(t) } }
                        Btn("اتصال", Color(0xFF1D4ED8), Modifier.weight(1f), small = true) { call { context.dial(t) } }
                    }
                    Btn("شاشة", Primary, Modifier.weight(1f), small = true) { call {} }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Btn("✏️ العدد", Gray, Modifier.weight(1f), small = true) { editing = t }
                    Btn("✓ دخل", Green, Modifier.weight(1f), small = true) {
                        val key = tableOf(t)
                        if (key != null) { // له طاولة محددة: يدخل إليها مباشرة
                            Hall.unbook(context, t.id); vm.update(t.copy(status = Status.SEATED)); Hall.mark(context, key, true)
                        } else if (Hall.config.isEmpty()) vm.update(t.copy(status = Status.SEATED)) else Hall.seating = t
                    }
                    Btn("✕ إلغاء", Gray, Modifier.weight(1f), small = true) { release(t); vm.update(t.copy(status = Status.CANCELLED)) }
                }
            }
        }
    }
}

// وقت الحجز: 7:45 م، مع "غداً" أو التاريخ إن لم يكن اليوم
private fun reservedText(ms: Long): String {
    val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    val today = java.util.Calendar.getInstance()
    val tomorrow = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, 1) }
    fun same(a: java.util.Calendar, b: java.util.Calendar) =
        a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
            a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
    val day = when {
        same(c, today) -> ""
        same(c, tomorrow) -> " (غداً)"
        else -> " (%d/%d)".format(Locale.US, c.get(java.util.Calendar.DAY_OF_MONTH), c.get(java.util.Calendar.MONTH) + 1)
    }
    return clock(ms) + day
}

// ساعة الحجز؛ إن كان الوقت قد مضى اليوم يُحسب لغدٍ
private fun pickTime(context: android.content.Context, onPick: (Long) -> Unit) {
    val now = java.util.Calendar.getInstance()
    android.app.TimePickerDialog(context, { _, h, m ->
        val t = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        if (t.timeInMillis <= System.currentTimeMillis()) t.add(java.util.Calendar.DAY_OF_YEAR, 1)
        onPick(t.timeInMillis)
    }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), false).show()
}

// خانة الحجوزات: الحجوزات القادمة مرتبة بالوقت
@Composable
fun Reservations(vm: QueueViewModel, list: List<Ticket>) {
    val context = LocalContext.current
    val now by produceState(System.currentTimeMillis()) {
        while (true) { delay(1000); value = System.currentTimeMillis() }
    }
    LazyVerticalGrid(GridCells.Adaptive(340.dp), contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (list.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text("لا توجد حجوزات", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
        items(list, key = { it.id }) { t ->
            Panel {
                Text("🗓 ${reservedText(t.reservedFor)}", color = Accent, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                val left = ((t.reservedFor - now) / 60_000).toInt().coerceAtLeast(0)
                Text(if (left < 60) "بعد $left د" else "بعد ${left / 60} س ${left % 60} د", color = Muted)
                if (t.name.isNotEmpty()) Text(t.name, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("${t.people} أفراد • ${if (t.family) "عائلة" else "شباب"}", fontWeight = FontWeight.Bold)
                if (t.phone.isNotEmpty()) Text(t.phone, color = Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (t.phone.isNotEmpty()) Btn("اتصال", Color(0xFF1D4ED8), Modifier.weight(1f)) { context.dial(t) }
                    Btn("▶ تفعيل الآن", Green, Modifier.weight(1f)) { vm.activateNow(t) }
                }
                BookTable(t)
                Btn("✕ إلغاء الحجز", Gray, Modifier.fillMaxWidth()) { Hall.unbook(context, t.id); vm.update(t.copy(status = Status.CANCELLED)) }
            }
        }
    }
}

@Composable
fun Display(list: List<Ticket>, speak: (Ticket) -> Unit) {
    val called = list.filter { it.status == Status.CALLED }.sortedByDescending { it.calledAt }
    val tablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
    LazyVerticalGrid(GridCells.Adaptive(280.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) { Text("تفضلوا بالدخول", Modifier.fillMaxWidth(), textAlign = TextAlign.Center, fontSize = 30.sp) }
        items(called, key = { it.id }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("🔊 إعادة النداء ${it.number}", Teal, Modifier.fillMaxWidth()) { speak(it) }
            Panel {
                Text("${it.number}", Modifier.fillMaxWidth(), color = Accent, fontSize = if (tablet) 140.sp else 96.sp,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                if (it.name.isNotEmpty()) Text(it.name, Modifier.fillMaxWidth(), fontSize = 32.sp,
                    textAlign = TextAlign.Center)
            }
            }
        }
    }
}

@Composable
fun rememberSpeaker(): (Ticket) -> Unit {
    val context = LocalContext.current
    var ready by remember { mutableStateOf(false) }
    val tts = remember {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = engine!!.setLanguage(Locale("ar")) >= TextToSpeech.LANG_AVAILABLE
            }
        }
        engine!!
    }
    DisposableEffect(Unit) { onDispose { tts.shutdown() } }
    return { t ->
        if (ready) tts.speak("الدور رقم ${t.number}، ${t.name}، تفضلوا بالدخول", TextToSpeech.QUEUE_ADD, null, "n${t.number}")
        else Toast.makeText(context, "الصوت العربي غير جاهز على هذا الجهاز", Toast.LENGTH_LONG).show()
    }
}

// تنبيه صوتي للموظف مرة واحدة لكل مهلة منتهية
@Composable
fun ExpiryAlert(list: List<Ticket>) {
    val context = LocalContext.current
    val current by rememberUpdatedState(list)
    LaunchedEffect(Unit) {
        val alerted = mutableSetOf<Pair<Long, Long>>()
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
        try {
            while (true) {
                delay(1000)
                current.forEach { t ->
                    val called = t.calledAt ?: return@forEach
                    if (t.status == Status.CALLED &&
                        System.currentTimeMillis() >= called + GRACE_MINUTES * 60_000 &&
                        alerted.add(t.id to called)) {
                        context.alertSound(AudioManager.STREAM_MUSIC)
                        Toast.makeText(context, "انتهت مهلة الدور ${t.number}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } finally { tone.release() }
    }
}
