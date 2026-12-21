package com.example.queue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.net.*

private const val PORT = 8765
private val Busy = Color(0xFFDC2626)
private val Coming = Color(0xFFD97706)
private val Free = Color(0xFF16A34A)
private fun Context.hallPrefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)

// الإعداد: لكل طابق كراسي كل طاولة مفصولة بمسافات، وينتهي كل طابق بـ ";" (مثال "4 4 6;2 8;")
private fun rawFloors(s: String) = s.split(";").dropLast(1)
private fun parse(s: String) = rawFloors(s).map { f -> f.split(" ").mapNotNull { it.toIntOrNull() }.filter { it > 0 } }

// الجهاز الرئيسي: يحفظ حالة الطاولات ويستقبل نداءات أجهزة الطوابق
object Hall {
    var config by mutableStateOf("")
    var busy by mutableStateOf(setOf<String>())
    val calls = mutableStateListOf<String>() // "طابق-طاولة"
    private var server: ServerSocket? = null
    var youth by mutableStateOf("") // لكل طابق أرقام طاولات الشباب، والباقي عوائل

    fun isYouth(src: String, f: Int, t: Int) =
        src.split(";").getOrNull(f - 1)?.split(" ")?.any { it.toIntOrNull() == t } == true
    // إن لم تُحدد أي طاولة للشباب فلا يوجد فصل
    fun fits(key: String, family: Boolean): Boolean {
        if (youth.none { it.isDigit() }) return true
        val (f, t) = key.split("-").map { it.toInt() }
        return isYouth(youth, f, t) != family
    }
    var coming by mutableStateOf(mapOf<String, Int>()) // طاولة -> رقم دور الزبون القادم إليها
    var seating by mutableStateOf<Ticket?>(null)        // زبون ينتظر اختيار طاولته

    private fun saveComing(c: Context) = c.hallPrefs().edit()
        .putString("coming", coming.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
    fun assign(c: Context, key: String, number: Int) {
        if (key in busy) mark(c, key, false)
        calls.remove(key)
        coming = coming + (key to number); saveComing(c)
    }
    fun free(chairsNeeded: Int, family: Boolean): List<Pair<String, Int>> = parse(config).flatMapIndexed { f, l ->
        l.mapIndexed { t, chairs -> "${f + 1}-${t + 1}" to chairs }
    }.filter { it.second >= chairsNeeded && fits(it.first, family) && it.first !in busy && it.first !in coming }.sortedBy { it.second }
    var since by mutableStateOf(mapOf<String, Long>()) // لحظة جلوس كل طاولة
    var history by mutableStateOf(listOf<Int>())       // آخر 30 مدة جلوس بالدقائق

    fun minutes(key: String) = since[key]?.let { ((System.currentTimeMillis() - it) / 60000).toInt() }
    fun average() = if (history.isEmpty()) 45 else history.average().toInt()

    // الانتظار المتوقع لزبون جديد: يوزع المنتظرين قبله على أقرب طاولة تناسبهم
    fun estimate(ahead: List<Pair<Int, Boolean>>, people: Int, family: Boolean): Int? {
        val avg = average()
        val tables = parse(config).flatMapIndexed { f, l -> l.mapIndexed { t, chairs ->
            val key = "${f + 1}-${t + 1}"
            Triple(key, chairs, if (key in coming) avg else if (key in busy) maxOf(avg - (minutes(key) ?: 0), 5) else 0)
        } }.toMutableList()
        fun take(n: Int, fam: Boolean): Int? {
            val i = tables.indices.filter { tables[it].second >= n && fits(tables[it].first, fam) }
                .minWithOrNull(compareBy<Int>({ tables[it].third }, { tables[it].second })) ?: return null
            val free = tables[i].third
            tables[i] = tables[i].copy(third = free + avg)
            return free
        }
        ahead.forEach { take(it.first, it.second) }
        return take(people, family)
    }

    fun load(c: Context) {
        youth = c.hallPrefs().getString("youth", "") ?: ""
        config = c.hallPrefs().getString("floors", "") ?: ""
        if (':' in config) config = config.split(",").joinToString("") { f ->
            val (n, ch) = f.split(":")
            List(n.toInt()) { ch }.joinToString(" ") + ";"
        }
        busy = c.hallPrefs().getStringSet("busy", emptySet())!!.toSet()
        since = c.hallPrefs().getString("since", "")!!.split(",").filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=").toLong() }
        coming = c.hallPrefs().getString("coming", "")!!.split(",").filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=").toInt() }
        history = c.hallPrefs().getString("history", "")!!.split(",").mapNotNull { it.toIntOrNull() }
    }
    fun mark(c: Context, key: String, full: Boolean) {
        if (key in coming) { coming = coming - key; saveComing(c) }
        if (full && key !in busy) since = since + (key to System.currentTimeMillis())
        if (!full) {
            // الضغطات الخاطئة (أقل من 3 دقائق) والمنسية (أكثر من 5 ساعات) لا تدخل المتوسط
            minutes(key)?.let { if (it in 3..300) history = (history + it).takeLast(30) }
            since = since - key
        }
        busy = if (full) busy + key else busy - key
        calls.remove(key)
        c.hallPrefs().edit().putStringSet("busy", busy)
            .putString("since", since.entries.joinToString(",") { "${it.key}=${it.value}" })
            .putString("history", history.joinToString(",")).apply()
    }
    fun code(c: Context): String = c.hallPrefs().getString("code", null)
        ?: (1000..9999).random().toString().also { c.hallPrefs().edit().putString("code", it).apply() }

    fun start(c: Context) {
        if (server != null) return
        val app = c.applicationContext
        val s = runCatching { ServerSocket(PORT) }.getOrNull() ?: return
        server = s
        val main = Handler(Looper.getMainLooper())
        Thread {
            while (!s.isClosed) runCatching {
                s.accept().use { k ->
                    k.soTimeout = 3000
                    val p = k.getInputStream().bufferedReader().readLine().orEmpty().split("|")
                    if (p.size == 3 && p[0] == code(app)) {
                        main.post {
                            if (p[1] == "CALL" && p[2] !in calls && p[2] !in coming) {
                                if (p[2] in busy) mark(app, p[2], false)
                                calls.add(p[2])
                            }
                            if (p[1] == "SEAT" && p[2] in coming) mark(app, p[2], true)
                            if (p[1] == "BUSY") mark(app, p[2], true)
                        }
                        k.getOutputStream().write("$config|${busy.joinToString(",")}|${calls.joinToString(",")}|${since.keys.joinToString(",") { "$it=${minutes(it)}" }}|${coming.entries.joinToString(",") { "${it.key}=${it.value}" }}|$youth\n".toByteArray())
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }
    fun stop() { server?.close(); server = null }
}

private fun myIp() = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
}.getOrNull() ?: "غير متصل بالواي فاي"

private suspend fun send(ip: String, line: String): List<String>? = withContext(Dispatchers.IO) {
    runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip.trim(), PORT), 2000); s.soTimeout = 2000
            s.getOutputStream().write("$line\n".toByteArray())
            s.getInputStream().bufferedReader().readLine()?.split("|")
        }
    }.getOrNull()
}

// تنبيه الجهاز الرئيسي: يقترح أول منتظر يناسب عدد الكراسي
@Composable
fun TableAlert(vm: QueueViewModel, list: List<Ticket>) {
    val c = LocalContext.current
    val pending = Hall.seating
    if (pending != null) { SeatPicker(vm, pending); return }
    val key = Hall.calls.firstOrNull() ?: return
    val (f, t) = key.split("-").map { it.toIntOrNull() ?: 1 }
    val chairs = parse(Hall.config).getOrNull(f - 1)?.getOrNull(t - 1) ?: 0
    val next = list.firstOrNull { it.status == Status.WAITING && it.people <= chairs && Hall.fits(key, it.family) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("🔔 الطابق $f يطلب ضيوفاً") },
        text = { Text("طاولة $t ($chairs كراسي)\n" + if (next == null) "لا يوجد منتظر يناسبها" else "التالي: دور ${next.number} ${next.name} (${next.people} أشخاص)") },
        confirmButton = {
            if (next != null) Row {
                TextButton({ vm.update(next.copy(status = Status.CALLED, calledAt = System.currentTimeMillis())); Hall.assign(c, key, next.number) }) { Text("📢 نادِه") }
                TextButton({ vm.update(next.copy(status = Status.SEATED)); Hall.assign(c, key, next.number) }) { Text("✓ أدخله") }
            }
        },
        dismissButton = { TextButton({ Hall.calls.remove(key) }) { Text("إغلاق") } }
    )
}

@Composable
private fun SeatPicker(vm: QueueViewModel, ticket: Ticket) {
    val c = LocalContext.current
    fun enter(key: String?) {
        vm.update(ticket.copy(status = Status.SEATED))
        if (key != null) Hall.assign(c, key, ticket.number)
        Hall.seating = null
    }
    val free = Hall.free(ticket.people, ticket.family)
    AlertDialog(
        onDismissRequest = { Hall.seating = null },
        title = { Text("طاولة الدور ${ticket.number} (${ticket.people} أشخاص)") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                if (free.isEmpty()) Text("لا توجد طاولة فارغة تناسب العدد")
                free.forEach { (key, chairs) ->
                    val (f, t) = key.split("-")
                    TextButton({ enter(key) }) { Text("الطابق $f · طاولة $t · $chairs كراسي") }
                }
            }
        },
        confirmButton = { TextButton({ enter(null) }) { Text("دخول بلا طاولة") } },
        dismissButton = { TextButton({ Hall.seating = null }) { Text("رجوع") } }
    )
}

@Composable
fun Tables(manager: Boolean) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var floorMode by remember { mutableStateOf(c.hallPrefs().getBoolean("floorMode", false)) }
    var ip by remember { mutableStateOf(c.hallPrefs().getString("hostIp", "")!!) }
    var code by remember { mutableStateOf(c.hallPrefs().getString("hostCode", "")!!) }
    var remote by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(floorMode) {
        while (floorMode) { remote = send(ip, "$code|GET|-"); delay(3000) }
    }
    val config = if (floorMode) remote?.getOrNull(0).orEmpty() else Hall.config
    val busy = if (floorMode) remote?.getOrNull(1).orEmpty().split(",").toSet() else Hall.busy
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(30000); tick++ } }
    val times = if (floorMode) remote?.getOrNull(3).orEmpty().split(",").filter { "=" in it }
        .associate { it.substringBefore("=") to it.substringAfter("=").toIntOrNull() }
        else tick.let { Hall.since.keys.associateWith { Hall.minutes(it) } }
    val coming = if (floorMode) remote?.getOrNull(4).orEmpty().split(",").filter { "=" in it }
        .associate { it.substringBefore("=") to (it.substringAfter("=").toIntOrNull() ?: 0) } else Hall.coming
    val youth = if (floorMode) remote?.getOrNull(5).orEmpty() else Hall.youth
    var myFloor by remember { mutableIntStateOf(c.hallPrefs().getInt("myFloor", 0)) } // 0 = كل الطوابق
    fun mine(f: Int) = !floorMode || myFloor == 0 || myFloor == f
    val shown = coming.filterKeys { mine(it.substringBefore("-").toInt()) }
    var confirm by remember { mutableStateOf<String?>(null) }
    confirm?.takeIf { it in coming }?.let { key ->
        val (f, t) = key.split("-")
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("دور ${coming[key]} · الطابق $f طاولة $t") },
            text = { Text("هل جلس الزبون؟") },
            confirmButton = { TextButton({
                if (floorMode) scope.launch { send(ip, "$code|SEAT|$key")?.let { remote = it } }
                else Hall.mark(c, key, true)
                confirm = null
            }) { Text("✓ جلس") } },
            dismissButton = { TextButton({ if (!floorMode) Hall.mark(c, key, false); confirm = null }) {
                Text(if (floorMode) "ليس بعد" else "لم يحضر: تفريغ") } }
        )
    }
    val calling = if (floorMode) remote?.getOrNull(2).orEmpty().split(",").toSet() else Hall.calls.toSet()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (manager || floorMode || Hall.config.isEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!floorMode, { floorMode = false; c.hallPrefs().edit().putBoolean("floorMode", false).apply(); Hall.start(c) }, { Text("الجهاز الرئيسي") })
            FilterChip(floorMode, { floorMode = true; c.hallPrefs().edit().putBoolean("floorMode", true).apply(); Hall.stop() }, { Text("جهاز طابق") })
        }
        if (floorMode) {
            OutlinedTextField(ip, { ip = it; c.hallPrefs().edit().putString("hostIp", it).apply() }, label = { Text("عنوان الجهاز الرئيسي") }, singleLine = true)
            OutlinedTextField(code, { code = it; c.hallPrefs().edit().putString("hostCode", it).apply() }, label = { Text("رمز الربط") }, singleLine = true)
            Text(if (remote == null) "⚠️ غير متصل" else "✅ متصل")
        } else {
            Text("للربط: العنوان ${myIp()} · الرمز ${Hall.code(c)}")
            if (manager) {
                val floors = rawFloors(Hall.config)
                fun save(l: List<String>) {
                    Hall.config = l.joinToString("") { "$it;" }
                    c.hallPrefs().edit().putString("floors", Hall.config).apply()
                }
                val young = List(floors.size) { Hall.youth.split(";").getOrElse(it) { "" } }
                floors.forEachIndexed { i, text ->
                    OutlinedTextField(text, { v ->
                        val clean = v.map { it.digitToIntOrNull()?.digitToChar() ?: ' ' }.joinToString("")
                        save(floors.toMutableList().also { it[i] = clean })
                    }, Modifier.fillMaxWidth(), label = { Text("ط${i + 1}: كراسي كل طاولة (مثال 2 4 4 6)") })
                    OutlinedTextField(young[i], { v ->
                        val clean = v.map { it.digitToIntOrNull()?.digitToChar() ?: ' ' }.joinToString("")
                        Hall.youth = young.toMutableList().also { it[i] = clean }.joinToString("") { "$it;" }
                        c.hallPrefs().edit().putString("youth", Hall.youth).apply()
                    }, Modifier.fillMaxWidth(), label = { Text("ط${i + 1}: أرقام طاولات الشباب (الباقي عوائل)") })
                }
                Row {
                    TextButton({ save(floors + "4 4 4 4") }) { Text("+ طابق") }
                    if (floors.isNotEmpty()) TextButton({ save(floors.dropLast(1)) }) { Text("− حذف آخر طابق") }
                }
            }
        }
        Text(if (floorMode) "اضغط الطاولة الجاهزة لطلب ضيوف 🔔" else "اضغط الطاولة للتبديل: خضراء فارغة، حمراء مشغولة")
        if (!floorMode) Text("متوسط مدة الجلوس: ${Hall.average()} دقيقة" + if (Hall.history.isEmpty()) " (تقديرية حتى تنتهي أول جلسة)" else "")
        if (floorMode) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (0..parse(config).size).forEach { n ->
                FilterChip(myFloor == n, { myFloor = n; c.hallPrefs().edit().putInt("myFloor", n).apply() },
                    { Text(if (n == 0) "كل الطوابق" else "طابق $n") })
            }
        }
        shown.forEach { (key, number) ->
            val (f, t) = key.split("-")
            Btn("🚶 دور $number قادم · ط$f طاولة $t", Coming, Modifier.fillMaxWidth()) { confirm = key }
        }
        parse(config).forEachIndexed { f, chairs ->
            if (!mine(f + 1)) return@forEachIndexed
            Text("الطابق ${f + 1} · ${chairs.size} طاولات", style = MaterialTheme.typography.titleMedium)
            (1..chairs.size).chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { t ->
                        val key = "${f + 1}-$t"
                        val waiting = key in calling
                        Btn((if (waiting) "🔔 " else "") + "$t · ${chairs[t - 1]}🪑" + (if (youth.none { it.isDigit() }) "" else if (Hall.isYouth(youth, f + 1, t)) " ش" else " ع") + (times[key]?.let { " · ⏱${it}د" } ?: ""), if (key in coming) Coming else if (key in busy) Busy else Free, Modifier.weight(1f)) {
                            if (key in coming) confirm = key
                            else if (floorMode) scope.launch { send(ip, "$code|CALL|$key")?.let { remote = it } }
                            else Hall.mark(c, key, key !in Hall.busy)
                        }
                    }
                    repeat(2 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

// خدمة دائمة: تبقي الربط يعمل والشاشة مطفأة، وتطلق التنبيه على الاستقبال وأجهزة الطوابق
class AlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun note(channel: String, title: String, importance: Int): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, channel, importance).apply { setSound(null, null); enableVibration(channel == "نداء") })
            Notification.Builder(this, channel)
        } else Notification.Builder(this).setPriority(if (channel == "نداء") Notification.PRIORITY_HIGH else Notification.PRIORITY_LOW)
            .setVibrate(if (channel == "نداء") longArrayOf(0, 500, 300, 500) else null)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return b.setSmallIcon(android.R.drawable.ic_popup_reminder).setContentTitle(title).setContentIntent(open).setAutoCancel(true).build()
    }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        val n = note("الربط", "طابور المطعم: التنبيهات تعمل", 2)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, n)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "queue:alerts").apply { acquire() }
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "queue:wifi").apply { acquire() }
        Hall.load(this)
        scope.launch {
            var seen = setOf<String>()
            while (true) {
                val prefs = hallPrefs()
                var now: Set<String>? = null
                if (prefs.getBoolean("floorMode", false)) {
                    val mine = prefs.getInt("myFloor", 0)
                    val reply = send(prefs.getString("hostIp", "")!!, "${prefs.getString("hostCode", "")}|GET|-")
                    now = reply?.getOrNull(4)?.split(",")?.filter { "=" in it && (mine == 0 || it.startsWith("$mine-")) }?.toSet()
                } else {
                    Hall.start(this@AlertService)
                    now = Hall.calls.toSet()
                }
                if (now != null) {
                    (now - seen).forEach { item ->
                        val (f, t) = item.substringBefore("=").split("-")
                        val title = if ("=" in item) "🚶 دور ${item.substringAfter("=")} قادم · طابق $f طاولة $t"
                            else "🔔 طابق $f طاولة $t يطلب ضيوفاً"
                        getSystemService(NotificationManager::class.java).notify(item.hashCode(), note("نداء", title, 4))
                        val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                        tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1500)
                        launch { delay(2000); tone.release() }
                    }
                    seen = now
                }
                delay(3000)
            }
        }
    }
    override fun onStartCommand(i: Intent?, flags: Int, id: Int) = START_STICKY
    override fun onDestroy() {
        scope.cancel(); wake?.release(); wifi?.release(); super.onDestroy()
    }
}
