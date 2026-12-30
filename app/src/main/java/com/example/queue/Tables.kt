package com.example.queue

import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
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
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
    var nums by mutableStateOf("") // أرقام مخصصة "طابق-ترتيب=رقم"، والمفتاح الداخلي لا يتغير
    fun num(key: String): Int = nums.split(",").firstOrNull { it.substringBefore("=") == key }
        ?.substringAfter("=")?.toIntOrNull() ?: key.substringAfter("-").toIntOrNull() ?: 0
    fun setNum(c: Context, key: String, n: Int) =
        saveNums(c, (nums.split(",").filter { it.isNotEmpty() && it.substringBefore("=") != key } + "$key=$n").joinToString(","))
    fun saveNums(c: Context, new: String) { nums = new; c.hallPrefs().edit().putString("nums", new).apply() }
    var config by mutableStateOf("")
    var map by mutableStateOf("") // "طابق-عنصر=خانة"، العنصر رقم طاولة أو D مدخل أو W شباك
    var busy by mutableStateOf(setOf<String>())
    var prep by mutableStateOf(setOf<String>()) // أُفرغت ويتم تحضيرها
    private fun setPrep(c: Context, new: Set<String>) { prep = new; c.hallPrefs().edit().putStringSet("prep", new).apply() }
    fun ready(c: Context, key: String) = setPrep(c, prep - key)
    var booked by mutableStateOf(mapOf<Long, Pair<String, Long>>()) // رقم الحجز -> (طاولة، وقت)
    private fun saveBooked(c: Context, new: Map<Long, Pair<String, Long>>) {
        booked = new
        c.hallPrefs().edit().putString("booked", new.entries.joinToString(",") { "${it.key}=${it.value.first}=${it.value.second}" }).apply()
    }
    fun book(c: Context, id: Long, key: String, at: Long) = saveBooked(c, booked + (id to (key to at)))
    fun unbook(c: Context, id: Long) { if (id in booked) saveBooked(c, booked - id) }
    // أقرب حجز للطاولة؛ يسقط تلقائياً بعد نصف ساعة من موعده
    fun booking(key: String): Map.Entry<Long, Pair<String, Long>>? = booked.entries
        .filter { it.value.first == key && it.value.second > System.currentTimeMillis() - 30 * 60000 }
        .minByOrNull { it.value.second }
    fun minutesTo(at: Long) = ((at - System.currentTimeMillis()) / 60000).toInt()
    // محجوزة لغير هذا الزبون إذا قرب الموعد بأقل من مدة جلوس متوسطة
    fun held(key: String, forId: Long = -1) = booking(key)?.takeIf { it.key != forId && minutesTo(it.value.second) <= average() }?.key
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
    // طلب الجهاز الفرعي: "طابق=1,3,5=1" (1 شباب، 0 عوائل)
    fun setSection(c: Context, request: String) {
        val part = request.split("=")
        if (part.size != 3) return
        val f = part[0].toIntOrNull() ?: return
        val floors = parse(config)
        if (f !in 1..floors.size) return
        val tables = part[1].split(",").mapNotNull { it.toIntOrNull() }.filter { it in 1..floors[f - 1].size }
        val all = floors.indices.map { n -> youth.split(";").getOrElse(n) { "" }.split(" ").mapNotNull { it.toIntOrNull() }.toSet() }.toMutableList()
        all[f - 1] = if (part[2] == "1") all[f - 1] + tables else all[f - 1] - tables.toSet()
        youth = all.joinToString("") { it.sorted().joinToString(" ") + ";" }
        c.hallPrefs().edit().putString("youth", youth).apply()
    }
    var coming by mutableStateOf(mapOf<String, Int>()) // طاولة -> رقم دور الزبون القادم إليها
    var seating by mutableStateOf<Ticket?>(null)        // زبون ينتظر اختيار طاولته

    private fun saveComing(c: Context) = c.hallPrefs().edit()
        .putString("coming", coming.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
    var assigned = mapOf<Int, Long>() // رقم الدور -> وقت تحديد طاولته
    var joined by mutableStateOf(setOf<String>()) // مجموعة مدمجة "1-2+1-3+1-4"
    private fun saveJoined(c: Context, new: Set<String>) { joined = new; c.hallPrefs().edit().putStringSet("joined", new).apply() }
    fun partners(key: String): List<String> = joined.map { it.split("+") }.firstOrNull { key in it }.orEmpty() - key
    // كل زوج فارغ في الطابق نفسه يكفي العدد معاً: المتجاورتان أولاً، ثم الأقل كراسي
    fun pairs(people: Int, family: Boolean, forId: Long): List<Triple<String, String, Int>> {
        val open = free(1, family, forId).toMap()
        return parse(config).flatMapIndexed { f, chairs ->
            chairs.indices.flatMap { i -> (i + 1 until chairs.size).mapNotNull { j ->
                val a = "${f + 1}-${i + 1}"; val b = "${f + 1}-${j + 1}"
                val total = chairs[i] + chairs[j]
                if (a in open && b in open && total >= people) Triple(a, b, total) else null
            } }
        }.sortedWith(compareBy<Triple<String, String, Int>>({ (a, b) -> !touches(map, a.substringBefore("-").toInt(), parse(config)[a.substringBefore("-").toInt() - 1], a.substringAfter("-").toInt(), b.substringAfter("-").toInt()) }, { it.third }))
    }
    fun assign(c: Context, key: String, number: Int, second: String, vararg more: String) {
        val group = listOf(key, second) + more
        group.forEach { if (it in busy) mark(c, it, false) }
        saveJoined(c, joined + group.joinToString("+"))
        assigned = assigned + (number to System.currentTimeMillis())
        c.hallPrefs().edit().putString("assigned", assigned.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
        group.forEach { ready(c, it); calls.remove(it); coming = coming + (it to number) }
        saveComing(c)
    }
    fun assign(c: Context, key: String, number: Int) {
        assigned = assigned + (number to System.currentTimeMillis())
        c.hallPrefs().edit().putString("assigned", assigned.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
        if (key in busy) mark(c, key, false)
        ready(c, key)
        calls.remove(key)
        coming = coming + (key to number); saveComing(c)
    }
    fun free(chairsNeeded: Int, family: Boolean, forId: Long = -1): List<Pair<String, Int>> = parse(config).flatMapIndexed { f, l ->
        l.mapIndexed { t, chairs -> "${f + 1}-${t + 1}" to chairs }
    }.filter { it.second >= chairsNeeded && fits(it.first, family) && it.first !in busy && it.first !in coming && it.first !in prep && held(it.first, forId) == null }.sortedBy { it.second }
    var since by mutableStateOf(mapOf<String, Long>()) // لحظة جلوس كل طاولة
    var history by mutableStateOf(listOf<Int>())       // آخر 30 مدة جلوس بالدقائق

    fun minutes(key: String) = since[key]?.let { ((System.currentTimeMillis() - it) / 60000).toInt() }
    var fixedAvg by mutableStateOf(0) // دقائق يحددها المدير، و0 يعني الحساب التلقائي
    fun setAverage(c: Context, minutes: Int) { fixedAvg = minutes; c.hallPrefs().edit().putInt("fixedAvg", minutes).apply() }
    fun resetHistory(c: Context) { history = emptyList(); c.hallPrefs().edit().putString("history", "").apply() }
    fun average() = if (fixedAvg > 0) fixedAvg else if (history.isEmpty()) 45 else history.average().toInt()

    // الانتظار المتوقع لزبون جديد: يوزع المنتظرين قبله على أقرب طاولة تناسبهم
    // later: حجوزات بلا طاولة محددة (بعد كم دقيقة، العدد، عوائل)
    fun estimate(ahead: List<Pair<Int, Boolean>>, people: Int, family: Boolean, later: List<Triple<Int, Int, Boolean>> = emptyList()): Int? {
        val avg = average()
        val tables = parse(config).flatMapIndexed { f, l -> l.mapIndexed { t, chairs ->
            val key = "${f + 1}-${t + 1}"
            var ready = if (key in coming) avg else if (key in busy) maxOf(avg - (minutes(key) ?: 0), 5) else if (key in prep) 5 else 0
            // الطاولة المحجوزة قريباً تبقى لصاحب الحجز
            booking(key)?.let { val at = maxOf(minutesTo(it.value.second), 0); if (at < ready + avg) ready = maxOf(ready, at) + avg }
            Triple(key, chairs, ready)
        } }
        // الحجز الذي يحين قبل دور الزبون يأخذ طاولة قبله
        var due = emptyList<Triple<Int, Int, Boolean>>()
        while (true) {
        val free = tables.toMutableList()
        fun take(n: Int, fam: Boolean, from: Int = 0): Int? {
            val i = free.indices.filter { free[it].second >= n && fits(free[it].first, fam) }
                .minWithOrNull(compareBy<Int>({ maxOf(free[it].third, from) }, { free[it].second })) ?: return null
            val start = maxOf(free[i].third, from)
            free[i] = free[i].copy(third = start + avg)
            return start
        }
        ahead.forEach { take(it.first, it.second) }
        due.forEach { take(it.second, it.third, it.first) }
        val result = take(people, family) ?: return null
        val now = later.filter { it.first <= result }.sortedBy { it.first }
        if (now.size <= due.size) return result
        due = now
        }
    }

    fun load(c: Context) {
        youth = c.hallPrefs().getString("youth", "") ?: ""
        map = c.hallPrefs().getString("map", "") ?: ""
        nums = c.hallPrefs().getString("nums", "") ?: ""
        config = c.hallPrefs().getString("floors", "") ?: ""
        if (':' in config) config = config.split(",").joinToString("") { f ->
            val (n, ch) = f.split(":")
            List(n.toInt()) { ch }.joinToString(" ") + ";"
        }
        busy = c.hallPrefs().getStringSet("busy", emptySet())!!.toSet()
        since = c.hallPrefs().getString("since", "")!!.split(",").filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=").toLong() }
        prep = c.hallPrefs().getStringSet("prep", emptySet())!!.toSet()
        coming = c.hallPrefs().getString("coming", "")!!.split(",").filter { "=" in it }
            .associate { it.substringBefore("=") to it.substringAfter("=").toInt() }
        booked = c.hallPrefs().getString("booked", "")!!.split(",").map { it.split("=") }.filter { it.size == 3 }
            .associate { it[0].toLong() to (it[1] to it[2].toLong()) }
        assigned = c.hallPrefs().getString("assigned", "")!!.split(",").filter { "=" in it }
            .associate { it.substringBefore("=").toInt() to it.substringAfter("=").toLong() }
        joined = c.hallPrefs().getStringSet("joined", emptySet())!!.toSet()
        fixedAvg = c.hallPrefs().getInt("fixedAvg", 0)
        history = c.hallPrefs().getString("history", "")!!.split(",").mapNotNull { it.toIntOrNull() }
    }
    // المدمجتان تتغيران معاً، وتُحسب الجلسة مرة واحدة، وينفك الدمج عند التفريغ
    fun mark(c: Context, key: String, full: Boolean) {
        val others = partners(key)
        val arrived = if (full) coming[key] else null
        arrived?.let { seatTicket(c, it) }
        markOne(c, key, full, true)
        if (others.isNotEmpty()) {
            others.forEach { markOne(c, it, full, false) }
            if (!full) saveJoined(c, joined.filterNot { key in it.split("+") }.toSet())
        }
    }
    // جلس من نودي إلى هذه الطاولة: يخرج من طابور الاستقبال ولو لم يُضغط «دخل»
    private fun seatTicket(c: Context, number: Int) {
        val app = c.applicationContext
        Thread {
            runBlocking {
                val dao = AppDb.get(app).dao()
                val t = dao.active().first().lastOrNull { it.status == Status.CALLED && it.number == number }
                if (t != null) {
                    dao.update(t.copy(status = Status.SEATED))
                    Handler(Looper.getMainLooper()).post { unbook(app, t.id) }
                }
            }
        }.start()
    }
    private fun markOne(c: Context, key: String, full: Boolean, record: Boolean) {
        if (key in coming) { coming = coming - key; saveComing(c) }
        if (full && key !in busy) since = since + (key to System.currentTimeMillis())
        if (!full) {
            // الضغطات الخاطئة (أقل من 3 دقائق) والمنسية (أكثر من 5 ساعات) لا تدخل المتوسط
            minutes(key)?.let { if (record && it in 3..300) history = (history + it).takeLast(30) }
            since = since - key
        }
        // وصل صاحب الحجز
        if (full) saveBooked(c, booked.filterValues { it.first != key || minutesTo(it.second) > 15 })
        setPrep(c, if (!full && key in busy) prep + key else prep - key)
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
                    k.soTimeout = 5000
                    val p = k.getInputStream().bufferedReader().readLine().orEmpty().split("|")
                    if (p.size == 3 && p[0] == code(app)) {
                        // المنتظرون من قاعدة البيانات مباشرة: رقم الدور=العدد=عائلة(1)، بلا أسماء أو هواتف
                        if (p[1] == "SEATCALLED") runBlocking {
                            val key = p[2].substringBefore("=")
                            val number = p[2].substringAfter("=").toIntOrNull()
                            val dao = AppDb.get(app).dao()
                            val ticket = dao.active().first().firstOrNull { it.status == Status.CALLED && it.number == number }
                            if (ticket != null && key !in busy && key !in coming) {
                                dao.update(ticket.copy(status = Status.SEATED))
                                main.post { unbook(app, ticket.id); mark(app, key, true) }
                            }
                        }
                        val waiting = runBlocking { AppDb.get(app).dao().active().first() }
                            .filter { (it.status == Status.WAITING || it.status == Status.CALLED) && it.number !in coming.values }
                            .joinToString(",") { "${it.number}=${it.people}=${if (it.family) 1 else 0}=${if (it.status == Status.CALLED) 1 else 0}" }
                        main.post {
                            if (p[1] == "CALL" && p[2] !in calls && p[2] !in coming) {
                                if (p[2] in busy) mark(app, p[2], false)
                                ready(app, p[2])
                                calls.add(p[2])
                            }
                            if (p[1] == "JOIN") p[2].split("+").let { two ->
                                if (two.size >= 2 && two.all { it !in busy && it !in coming && it !in prep } && calls.none { c -> c.split("+").any { it in two } }) calls.add(p[2])
                            }
                            if (p[1] == "SEAT" && p[2] in coming) mark(app, p[2], true)
                            if (p[1] == "BUSY") mark(app, p[2], true)
                            if (p[1] == "PREP" && p[2] in busy) mark(app, p[2], false)
                            if (p[1] == "READY") ready(app, p[2])
                            if (p[1] == "SECTION") setSection(app, p[2])
                        }
                        k.getOutputStream().write("$config|${busy.joinToString(",")}|${calls.joinToString(",")}|${since.keys.joinToString(",") { "$it=${minutes(it)}" }}|${coming.entries.joinToString(",") { "${it.key}=${it.value}" }}|$youth|$map|${prep.joinToString(",")}|${booked.values.map { it.first }.distinct().mapNotNull { k -> booking(k)?.let { "$k=${minutesTo(it.value.second)}" } }.joinToString(",")}|$waiting|$nums\n".toByteArray())
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }
    fun stop() { server?.close(); server = null }
}

// من قبل الزبون: المنتظرون قبله، ومن نودي ولم تُحدد له طاولة، والحجوزات القادمة
fun waitFor(list: List<Ticket>, reserved: List<Ticket>, id: Long?, people: Int, family: Boolean): Int? {
    val now = System.currentTimeMillis()
    val called = list.filter { t -> t.status == Status.CALLED && t.calledAt != null && now - t.calledAt < GRACE_MINUTES * 60000L &&
        (Hall.assigned[t.number] ?: 0L) < t.calledAt - 60000 }
    val waiting = list.takeWhile { it.id != id }.filter { it.status == Status.WAITING }
    return Hall.estimate((called + waiting).map { it.people to it.family }, people, family,
        reserved.filter { it.id !in Hall.booked }.map { Triple(maxOf(Hall.minutesTo(it.reservedFor), 0), it.people, it.family) })
}

private fun myIp() = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
}.getOrNull() ?: "غير متصل بالواي فاي"

private suspend fun send(ip: String, line: String): List<String>? = withContext(Dispatchers.IO) {
    runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip.trim(), PORT), 5000); s.soTimeout = 6000
            s.getOutputStream().write("$line\n".toByteArray())
            s.getInputStream().bufferedReader().readLine()?.split("|")
        }
    }.getOrNull()?.also { if (it.size > 10) Hall.nums = it[10] }
}

// يبحث عن الاستقبال في كل شبكة محلية متصل بها الجهاز؛ لا يرد إلا من يطابق رمزه
private suspend fun findHost(code: String): String? = withContext(Dispatchers.IO) {
    if (code.isBlank()) return@withContext null
    val prefixes = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }.map { it.hostAddress!!.substringBeforeLast(".") }.distinct()
    }.getOrDefault(emptyList())
    prefixes.firstNotNullOfOrNull { prefix ->
        (1..254).map { n ->
            async {
                runCatching {
                    Socket().use { s ->
                        s.connect(InetSocketAddress("$prefix.$n", PORT), 1500); s.soTimeout = 5000
                        s.getOutputStream().write("$code|GET|-\n".toByteArray())
                        "$prefix.$n".takeIf { s.getInputStream().bufferedReader().readLine()?.contains("|") == true }
                    }
                }.getOrNull()
            }
        }.awaitAll().firstNotNullOfOrNull { it }
    }
}

// تنبيه الجهاز الرئيسي: يقترح أول منتظر يناسب عدد الكراسي
@Composable
fun TableAlert(vm: QueueViewModel, list: List<Ticket>) {
    val c = LocalContext.current
    val pending = Hall.seating
    if (pending != null) { SeatPicker(vm, pending); return }
    val key = Hall.calls.firstOrNull() ?: return
    if ("+" in key) { JoinAlert(vm, list, key); return }
    val (f, t) = key.split("-").map { it.toIntOrNull() ?: 1 }
    val chairs = parse(Hall.config).getOrNull(f - 1)?.getOrNull(t - 1) ?: 0
    val holder = Hall.held(key)
    val next = list.firstOrNull { it.status == Status.WAITING && (holder == null || it.id == holder) && it.people <= chairs && Hall.fits(key, it.family) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("🔔 الطابق $f يطلب ضيوفاً") },
        text = { Text("طاولة ${Hall.num(key)} ($chairs كراسي)\n" + if (next == null) "لا يوجد منتظر يناسبها" else "التالي: دور ${next.number} ${next.name} (${next.people} أشخاص)") },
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
private fun JoinAlert(vm: QueueViewModel, list: List<Ticket>, call: String) {
    val c = LocalContext.current
    val group = call.split("+")
    val f = group[0].substringBefore("-").toInt()
    val chairs = parse(Hall.config).getOrNull(f - 1).orEmpty()
    val seats = group.map { chairs.getOrNull(it.substringAfter("-").toInt() - 1) ?: 0 }
    val still = group.none { it in Hall.busy || it in Hall.coming || it in Hall.prep }
    // أول منتظر لا تكفيه إحداهما وحدها ويكفيه عددهما معاً
    val next = if (!still) null else list.firstOrNull { t ->
        t.status == Status.WAITING && t.people > seats.max() && t.people <= seats.sum() &&
            group.all { k -> Hall.fits(k, t.family) && (Hall.held(k) == null || Hall.held(k) == t.id) }
    }
    fun take(t: Ticket, status: Status) {
        vm.update(if (status == Status.CALLED) t.copy(status = status, calledAt = System.currentTimeMillis()) else t.copy(status = status))
        Hall.calls.remove(call); Hall.assign(c, group[0], t.number, group[1], *group.drop(2).toTypedArray())
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("🔗 الطابق $f يطلب دمج ${group.size} طاولات") },
        text = { Text("طاولة ${group.joinToString(" + ") { "${Hall.num(it)}" }} (${seats.sum()} كراسي)\n" + when {
            !still -> "لم تعد الطاولات فارغة"
            next == null -> "لا توجد عائلة منتظرة تحتاج الدمج"
            else -> "التالي: دور ${next.number} ${next.name} (${next.people} أشخاص)"
        }) },
        confirmButton = { if (next != null) Row {
            TextButton({ take(next, Status.CALLED) }) { Text("📢 نادِه") }
            TextButton({ take(next, Status.SEATED) }) { Text("✓ أدخله") }
        } },
        dismissButton = { TextButton({ Hall.calls.remove(call) }) { Text("إغلاق") } }
    )
}

@Composable
private fun SeatPicker(vm: QueueViewModel, ticket: Ticket) {
    val c = LocalContext.current
    fun enter(key: String?, second: String? = null) {
        Hall.unbook(c, ticket.id)
        vm.update(ticket.copy(status = Status.SEATED))
        if (key != null && second != null) Hall.assign(c, key, ticket.number, second)
        else if (key != null) Hall.assign(c, key, ticket.number)
        Hall.seating = null
    }
    val free = Hall.free(ticket.people, ticket.family, ticket.id)
    AlertDialog(
        onDismissRequest = { Hall.seating = null },
        title = { Text("طاولة الدور ${ticket.number} (${ticket.people} أشخاص)") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                if (free.isEmpty()) {
                    val pairs = Hall.pairs(ticket.people, ticket.family, ticket.id)
                    Text(if (pairs.isEmpty()) "لا توجد طاولة فارغة تناسب العدد" else "لا توجد طاولة واحدة تكفي. يمكن دمج:")
                    pairs.forEach { (a, b, chairs) ->
                        val (f, t) = a.split("-")
                        TextButton({ enter(a, b) }) { Text("الطابق $f · طاولة ${Hall.num(a)} + ${Hall.num(b)} · $chairs كراسي") }
                    }
                }
                free.forEach { (key, chairs) ->
                    val (f, t) = key.split("-")
                    TextButton({ enter(key) }) { Text("الطابق $f · طاولة ${Hall.num(key)} · $chairs كراسي") }
                }
            }
        },
        confirmButton = { TextButton({ enter(null) }) { Text("دخول بلا طاولة") } },
        dismissButton = { TextButton({ Hall.seating = null }) { Text("رجوع") } }
    )
}

// شاشة الفتح: تحديد دور هذا الجهاز
// زر في بطاقة الحجز: يحدد طاولة لهذا الموعد
@Composable
fun BookTable(t: Ticket) {
    val c = LocalContext.current
    if (parse(Hall.config).isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val current = Hall.booked[t.id]?.first
    Btn(current?.let { "🪑 طابق ${it.substringBefore("-")} · طاولة ${Hall.num(it)}" } ?: "🪑 حدد طاولة", Booked, Modifier.fillMaxWidth()) { open = true }
    if (!open) return
    // تُستبعد الطاولات المحجوزة في وقت متقارب
    val tables = parse(Hall.config).flatMapIndexed { f, l -> l.mapIndexed { i, chairs -> "${f + 1}-${i + 1}" to chairs } }
        .filter { (key, chairs) -> chairs >= t.people && Hall.fits(key, t.family) && Hall.booked.none {
            it.key != t.id && it.value.first == key && kotlin.math.abs(it.value.second - t.reservedFor) < Hall.average() * 60000L } }
        .sortedBy { it.second }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("طاولة الحجز (${t.people} أفراد)") },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                if (tables.isEmpty()) Text("لا توجد طاولة تناسب العدد في هذا الوقت")
                tables.forEach { (key, chairs) ->
                    TextButton({ Hall.book(c, t.id, key, t.reservedFor); open = false }) {
                        Text("طابق ${key.substringBefore("-")} · طاولة ${Hall.num(key)} ($chairs كراسي)")
                    }
                }
            }
        },
        confirmButton = { if (current != null) TextButton({ Hall.unbook(c, t.id); open = false }) { Text("إلغاء التحديد") } },
        dismissButton = { TextButton({ open = false }) { Text("رجوع") } }
    )
}

@Composable
fun ModePicker(done: () -> Unit) {
    val c = LocalContext.current
    val floor = c.hallPrefs().getBoolean("floorMode", false)
    fun pick(f: Boolean) {
        c.hallPrefs().edit().putBoolean("floorMode", f).apply()
        if (f) Hall.stop()
        done()
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, androidx.compose.ui.Alignment.CenterVertically)) {
        Text("هذا الجهاز:", style = MaterialTheme.typography.titleLarge)
        Btn("🏠 رئيسي (الاستقبال)" + if (!floor) " ✓" else "", Free, Modifier.fillMaxWidth()) { pick(false) }
        Btn("🏢 فرعي (موظف الطابق)" + if (floor) " ✓" else "", Coming, Modifier.fillMaxWidth()) { pick(true) }
    }
}

@Composable
fun Tables(manager: Boolean) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var floorMode by remember { mutableStateOf(c.hallPrefs().getBoolean("floorMode", false)) }
    var ip by remember { mutableStateOf(c.hallPrefs().getString("hostIp", "")!!) }
    var code by remember { mutableStateOf(c.hallPrefs().getString("hostCode", "")!!) }
    var remote by remember { mutableStateOf<List<String>?>(null) }
    var fails by remember { mutableIntStateOf(0) }
    var allowed by remember { mutableStateOf(!floorMode || c.floorAllowed()) }
    LaunchedEffect(floorMode) {
        while (floorMode) { allowed = c.floorAllowed(); delay(60000) }
    }
    if (floorMode && !allowed) {
        FloorLock({ allowed = true }) { floorMode = false; c.hallPrefs().edit().putBoolean("floorMode", false).apply() }
        return
    }
    val offline = floorMode && (remote == null || fails >= 2)
    LaunchedEffect(floorMode) {
        while (floorMode) {
            var reply = send(ip, "$code|GET|-")
            // عند الفشل يبحث عن العنوان الجديد، ثم يعيد البحث كل خمس محاولات
            if (reply == null && fails % 5 == 0 && !c.hallPrefs().getBoolean("ipFixed", false)) findHost(code)?.let {
                ip = it; c.hallPrefs().edit().putString("hostIp", it).apply()
                reply = send(it, "$code|GET|-")
            }
            if (reply != null) { remote = reply; fails = 0 } else fails++
            delay(3000)
        }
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
    val prep = if (floorMode) remote?.getOrNull(7).orEmpty().split(",").toSet() else Hall.prep
    val reservedIn = if (floorMode) remote?.getOrNull(8).orEmpty().split(",").filter { "=" in it }
        .associate { it.substringBefore("=") to (it.substringAfter("=").toIntOrNull() ?: 0) }
        else tick.let { Hall.booked.values.map { it.first }.distinct().mapNotNull { k -> Hall.booking(k)?.let { k to Hall.minutesTo(it.value.second) } }.toMap() }
    fun clock(minutes: Int) = java.text.SimpleDateFormat("h:mm", java.util.Locale.US).format(java.util.Date(System.currentTimeMillis() + (minutes + 1) * 60000L))
    val map = if (floorMode) remote?.getOrNull(6).orEmpty() else Hall.map
    var myFloor by remember { mutableIntStateOf(c.hallPrefs().getInt("myFloor", 0)) } // 0 = كل الطوابق
    var hallFloor by remember { mutableIntStateOf(0) } // الطابق المعروض في الاستقبال
    val floorCount = parse(config).size
    val selected = if (floorMode) myFloor else if (hallFloor <= floorCount) hallFloor else 0
    fun mine(f: Int) = selected == f || (!floorMode && selected == 0) // الفرعي لطابقه فقط
    var setup by remember { mutableStateOf(false) }
    // الاستقبال يرى كل القادمين مهما كان الطابق المعروض
    val shown = coming.filterKeys { !floorMode || mine(it.substringBefore("-").toInt()) }
    var confirm by remember { mutableStateOf<String?>(null) }
    confirm?.takeIf { it in coming }?.let { key ->
        val (f, t) = key.split("-")
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("دور ${coming[key]} · الطابق $f طاولة ${Hall.num(key)}") },
            text = { Text("هل جلس الزبون؟") },
            confirmButton = { TextButton({
                if (floorMode) scope.launch { send(ip, "$code|SEAT|$key")?.let { remote = it } }
                else Hall.mark(c, key, true)
                confirm = null
            }) { Text("✓ جلس", fontSize = if (floorMode) 22.sp else 14.sp) } },
            dismissButton = { TextButton({ if (!floorMode) Hall.mark(c, key, false); confirm = null }) {
                Text(if (floorMode) "ليس بعد" else "لم يحضر: تفريغ", fontSize = if (floorMode) 22.sp else 14.sp) } }
        )
    }
    val calling = if (floorMode) remote?.getOrNull(2).orEmpty().split(",").toSet() else Hall.calls.toSet()
    val callingTables = calling.flatMap { it.split("+") }.toSet()

    if (setup) {
        BackHandler { setup = false }
        var section by remember { mutableIntStateOf(0) } // 0 الطوابق، 1 الخريطة، 2 الربط
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("⚙️ إعداد الصالة", style = MaterialTheme.typography.titleLarge)
                TextButton({ setup = false }) { Text("→ رجوع") }
            }
            if (floorMode) {
                SetupCard("📶 الربط بالاستقبال") {
                    SoundPicker()
                    OutlinedTextField(ip, { ip = it; c.hallPrefs().edit().putString("hostIp", it).apply() }, Modifier.fillMaxWidth(), label = { Text("عنوان الجهاز الرئيسي (يُكتشف تلقائياً)") }, singleLine = true)
                    var fixedIp by remember { mutableStateOf(c.hallPrefs().getBoolean("ipFixed", false)) }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(fixedIp, { fixedIp = it; c.hallPrefs().edit().putBoolean("ipFixed", it).apply() })
                        Text("📌 عنوان ثابت (بدون بحث تلقائي)")
                    }
                    OutlinedTextField(code, { code = it; c.hallPrefs().edit().putString("hostCode", it).apply() }, Modifier.fillMaxWidth(), label = { Text("رمز الربط") }, singleLine = true)
                    Text(if (remote == null) "⚠️ غير متصل" else "✅ متصل")
                }
                SetupCard("🏢 طابق هذا الجهاز") {
                    if (floorCount == 0) Text("تظهر الطوابق بعد الاتصال")
                    FloorChips(floorCount, myFloor, all = false) { myFloor = it; c.hallPrefs().edit().putInt("myFloor", it).apply() }
                }
            } else {
                if (manager) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("الطوابق", "الخريطة", "الربط").forEachIndexed { n, name -> FilterChip(section == n, { section = n }, { Text(name) }) }
                }
                if (!manager || section == 2) SetupCard("📶 ربط أجهزة الطوابق") {
                    SoundPicker()
                    Text("العنوان")
                    Text(myIp(), style = MaterialTheme.typography.headlineSmall)
                    Text("رمز الربط")
                    Text(Hall.code(c), style = MaterialTheme.typography.headlineMedium)
                }
                if (manager && section == 0) {
                    val floors = rawFloors(Hall.config)
                    fun save(l: List<String>) {
                        Hall.config = l.joinToString("") { "$it;" }
                        c.hallPrefs().edit().putString("floors", Hall.config).apply()
                    }
                    parse(Hall.config).forEachIndexed { i, chairs ->
                        SetupCard("الطابق ${i + 1} · ${chairs.size} طاولات · ${chairs.sum()} كرسي") { FloorEditor(i + 1) }
                    }
                    AverageCard()
                    Btn("+ إضافة طابق", Free, Modifier.fillMaxWidth()) { save(floors + "4 4 4 4") }
                    if (floors.isNotEmpty()) TextButton({
                        Hall.youth = Hall.youth.split(";").take(floors.size - 1).joinToString("") { "$it;" }
                        c.hallPrefs().edit().putString("youth", Hall.youth).apply()
                        save(floors.dropLast(1))
                    }) { Text("− حذف آخر طابق") }
                }
                if (manager && section == 1) {
                    if (Hall.config.isEmpty()) Text("أضف طابقاً أولاً")
                    else SetupCard("🗺️ ترتيب الخريطة") { MapEditor() }
                }
            }
        }
        return
    }

    // تأكيد قبل أي ضغطة تغيّر طاولة مشغولة، أو تطلب ضيوفاً من الطابق
    var ask by remember { mutableStateOf<String?>(null) }
    var sections by remember { mutableStateOf<Int?>(null) } // الطابق الذي تُغيَّر أقسامه
    sections?.takeIf { floorMode && !offline }?.let { f ->
        val chairs = parse(config).getOrNull(f - 1).orEmpty()
        var chosen by remember(f) { mutableStateOf(setOf<Int>()) }
        fun apply(young: Boolean) {
            val request = "$f=${chosen.joinToString(",")}=${if (young) 1 else 0}"
            scope.launch { send(ip, "$code|SECTION|$request") }
            sections = null
        }
        AlertDialog(
            onDismissRequest = { sections = null },
            title = { Text("اختر الطاولات · الطابق $f") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("المحدد: ${chosen.size}")
                Row {
                    TextButton({ chosen = (1..chairs.size).toSet() }) { Text("الكل") }
                    TextButton({ chosen = (1..chairs.size).filter { !Hall.isYouth(youth, f, it) }.toSet() }) { Text("العوائل") }
                    TextButton({ chosen = (1..chairs.size).filter { Hall.isYouth(youth, f, it) }.toSet() }) { Text("الشباب") }
                    TextButton({ chosen = emptySet() }) { Text("لا شيء") }
                }
                (1..chairs.size).chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { t ->
                            FilterChip(t in chosen, { chosen = if (t in chosen) chosen - t else chosen + t },
                                { Text("${Hall.num("$f-$t")} · ${if (Hall.isYouth(youth, f, t)) "شباب" else "عوائل"}") })
                        }
                    }
                }
            } },
            confirmButton = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("تحويل إلى شباب", Coming, Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty()) { apply(true) }
                Btn("تحويل إلى عوائل", Free, Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty()) { apply(false) }
                // كل محددة تنتقل إلى القسم الآخر
                Btn("🔁 عكس المحدد", Primary, Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty()) {
                    val (young, family) = chosen.partition { Hall.isYouth(youth, f, it) }
                    scope.launch {
                        if (young.isNotEmpty()) send(ip, "$code|SECTION|$f=${young.joinToString(",")}=0")
                        if (family.isNotEmpty()) send(ip, "$code|SECTION|$f=${family.joinToString(",")}=1")
                    }
                    sections = null
                }
                TextButton({ sections = null }) { Text("رجوع") }
            } }
        )
    }
    ask?.takeIf { !offline && it !in coming }?.let { key ->
        val (f, t) = key.split("-")
        val time = times[key]?.let { "\nمدة الجلوس: $it دقيقة" }.orEmpty() +
            reservedIn[key]?.let { "\n🗓 محجوزة الساعة ${clock(it)}" }.orEmpty()
        fun act(command: String, local: () -> Unit) {
            if (floorMode) scope.launch { send(ip, "$code|$command|$key")?.let { remote = it } } else local()
            ask = null
        }
        AlertDialog(
            onDismissRequest = { ask = null },
            title = { Text("الطابق $f · طاولة ${Hall.num(key)}") },
            text = { Text(when {
                key in prep -> "انتهى التحضير والطاولة جاهزة؟"
                key in busy -> "الطاولة مشغولة.$time" + (if (floorMode) "" else Hall.partners(key).let { p -> if (p.isEmpty()) "" else " مدمجة مع طاولة ${p.joinToString("، ") { "${Hall.num(it)}" }}." })
                else -> "الطاولة فارغة.$time"
            }) },
            confirmButton = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val all = Modifier.fillMaxWidth()
                when {
                    key in prep -> Btn("✓ جاهزة", Free, all) { act("READY") { Hall.ready(c, key) } }
                    key in busy -> Btn("✓ انتهوا (تحضير الطاولة)", Prep, all) { act("PREP") { Hall.mark(c, key, false) } }
                    else -> {
                        // من نادى عليهم الاستقبال: يختار الفرعي أيهم جلس على هذه الطاولة
                        if (floorMode) remote?.getOrNull(9).orEmpty().split(",").map { it.split("=") }
                            .filter { it.getOrNull(3) == "1" }.forEach { called ->
                                Btn("📢 جلس دور ${called[0]} (${called[1]} أفراد)", Coming, all) {
                                    scope.launch { send(ip, "$code|SEATCALLED|$key=${called[0]}")?.let { remote = it } }
                                    ask = null
                                }
                            }
                        Btn("🪑 جلسوا", Busy, all) { act("BUSY") { Hall.mark(c, key, true) } }
                        if (floorMode) Btn("🔔 اطلب ضيوفاً", Free, all) { act("CALL") {} }
                        val chairs = parse(config).getOrNull(f.toInt() - 1).orEmpty()
                        if (floorMode && t.toInt() <= chairs.size && key !in callingTables) {
                            val me = t.toInt()
                            val open = (1..chairs.size).filter { n ->
                                val other = "$f-$n"
                                n != me && other !in busy && other !in coming && other !in prep && other !in callingTables
                            }
                            var showJoin by remember(key) { mutableStateOf(false) }
                            var chosen by remember(key) { mutableStateOf(setOf<Int>()) }
                            if (open.isNotEmpty()) Btn(if (showJoin) "✕ إخفاء الدمج" else "🔗 دمج", Coming, all) { showJoin = !showJoin }
                            if (showJoin) {
                                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    (open + chosen).distinct().sorted().chunked(2).forEach { row ->
                                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                                            row.forEach { n ->
                                                val on = n in chosen
                                                TableShape(Hall.num("$f-$n"), chairs[n - 1], if (on) "✓ محددة" else "فارغة", "",
                                                    if (on) Coming else Free, Modifier.width(96.dp)) {
                                                    chosen = if (on) chosen - n else chosen + n
                                                }
                                            }
                                        }
                                    }
                                }
                                val total = chairs[me - 1] + chosen.sumOf { chairs[it - 1] }
                                Btn("✓ ادمج ($total كراسي)", Free, all, enabled = chosen.isNotEmpty()) {
                                    val group = (listOf(key) + chosen.sorted().map { "$f-$it" }).joinToString("+")
                                    scope.launch {
                                        val reply = send(ip, "$code|JOIN|$group")
                                        if (reply != null) remote = reply
                                        android.widget.Toast.makeText(c, if (reply == null) "لم يصل طلب الدمج. لا تلصق الطاولات" else "أُرسل للاستقبال. انتظر رقم الدور على الطاولات", android.widget.Toast.LENGTH_LONG).show()
                                    }
                                    ask = null
                                }
                            }
                        }
                    }
                }
                TextButton({ ask = null }, all) { Text("رجوع", fontSize = if (floorMode) 22.sp else 14.sp) }
            } }
        )
    }

    val visible = parse(config).flatMapIndexed { f, l -> if (mine(f + 1)) l.indices.map { "${f + 1}-${it + 1}" } else emptyList() }
    val busyCount = visible.count { it in busy && it !in coming }
    val comingCount = visible.count { it in coming }
    val prepCount = visible.count { it in prep && it !in coming }

    Column(Modifier.fillMaxSize()) {
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(if (!floorMode) "صالة المطعم" else if (offline) "⚠️ غير متصل" else if (selected == 0) "اختر طابقك" else "طابق $selected",
                style = if (floorMode) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
            TextButton({ setup = true }) { Text(if (floorMode) "⚙️" else "⚙️ إعداد الصالة", fontSize = if (floorMode) 24.sp else 14.sp) }
        }
        if (offline) Surface(Modifier.fillMaxWidth(), color = Busy, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(14.dp)) {
                Text("⚠️ انقطع الاتصال بالاستقبال", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("البيانات المعروضة قديمة. تأكد من الواي فاي ومن تشغيل جهاز الاستقبال.", color = Color.White, fontSize = 16.sp)
            }
        }
        // الفرعي: مربع صغير بالمنتظرين في الاستقبال، بترتيب الطابور
        if (floorMode && !offline) {
            val waiting = remote?.getOrNull(9).orEmpty().split(",").map { it.split("=") }.filter { it.size >= 3 }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), shadowElevation = 4.dp) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("⏳ المنتظرون (${waiting.size})", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (waiting.isEmpty()) Text("لا يوجد منتظرون", fontSize = 15.sp)
                    else Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        waiting.forEach { item ->
                            val (number, people, family) = item
                            Column(Modifier.clip(RoundedCornerShape(12.dp)).background(Coming).padding(horizontal = 10.dp, vertical = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(if (item.getOrNull(3) == "1") "📢 دور $number" else "دور $number", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                Text("$people أفراد · ${if (family == "1") "عائلة" else "شباب"}", color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        if (floorMode && floorCount > 0 && selected !in 1..floorCount)
            Btn("اختر طابق هذا الجهاز", Coming, Modifier.fillMaxWidth()) { setup = true }
        if (!floorMode) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("فارغة", visible.size - busyCount - comingCount - prepCount, Free, Modifier.weight(1f))
            Stat("مشغولة", busyCount, Busy, Modifier.weight(1f))
            Stat("تحضير", prepCount, Prep, Modifier.weight(1f))
            Stat("قادم", comingCount, Coming, Modifier.weight(1f))
        }
        if (!floorMode && floorCount > 1) FloorChips(floorCount, selected) { hallFloor = it }
        if (!floorMode) shown.forEach { (key, number) ->
            val (f, t) = key.split("-")
            Btn("🚶 دور $number قادم · ط$f طاولة ${Hall.num(key)}", Coming, Modifier.fillMaxWidth()) { confirm = key }
        }
        parse(config).forEachIndexed { f, chairs ->
            if (!mine(f + 1)) return@forEachIndexed
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), shadowElevation = 4.dp) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("الطابق ${f + 1} · ${chairs.size} طاولات", style = MaterialTheme.typography.titleMedium)
                    if (floorMode && !offline) TextButton({ sections = f + 1 }) { Text("🔁 تغيير شباب / عوائل") }
                    MapGrid(layout(map, f + 1, chairs), chairs) { id, cell ->
                        val t = id.toIntOrNull()
                        if (t == null) Marker(id, cell) else {
                            val key = "${f + 1}-$t"
                            val status = if (key in coming) "دور ${coming[key]}" else if (key in callingTables) "🔔 طلب"
                                else if (key in busy) times[key]?.let { "⏱ ${it}د" } ?: "مشغولة" else if (key in prep) "🧽 تحضير" else reservedIn[key]?.takeIf { it <= 120 }?.let { "🗓 ${clock(it)}" } ?: "فارغة"
                            val section = if (youth.none { it.isDigit() }) "" else if (Hall.isYouth(youth, f + 1, t)) "شباب " else "عوائل "
                            TableShape(Hall.num(key), chairs[t - 1], status, section, if (key in coming) Coming else if (key in busy) Busy else if (key in prep) Prep else if ((reservedIn[key] ?: 999) <= 15) Booked else Free, cell, floorMode) tap@{
                                if (offline) return@tap
                                if (key in coming) confirm = key
                                else ask = key
                            }
                        }
                    }
                }
            }
        }
        if (!floorMode) Text("متوسط مدة الجلوس: ${Hall.average()} دقيقة" + if (Hall.fixedAvg > 0) " (يدوي)" else if (Hall.history.isEmpty()) " (تقديرية)" else "",
            style = MaterialTheme.typography.bodySmall)
    }
    // أسفل الشاشة ليصل إليه الإبهام، والباقي يظهر برتقالياً على الخريطة
    if (floorMode && !offline) shown.entries.take(2).forEach { (key, number) ->
        val (f, t) = key.split("-")
        Raised(Coming, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), onClick = { confirm = key }) {
            Text("🚶 دور $number قادم", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text("ط$f · طاولة ${Hall.num(key)} · اضغط عند الجلوس", color = Color.White, fontSize = 16.sp)
        }
    }
    }
}

// إدخال الطاولات باللمس: أضف حسب الحجم، ثم اضغط الطاولة لتعديلها
@Composable
private fun FloorEditor(f: Int) {
    val c = LocalContext.current
    var picked by remember { mutableStateOf<Int?>(null) }
    val chairs = parse(Hall.config).getOrNull(f - 1) ?: return
    val floorCount = rawFloors(Hall.config).size
    val young = List(floorCount) { n -> Hall.youth.split(";").getOrElse(n) { "" }.split(" ").mapNotNull { it.toIntOrNull() }.toSet() }
    val mine = young[f - 1]
    fun saveChairs(list: List<Int>) {
        Hall.config = rawFloors(Hall.config).toMutableList().also { it[f - 1] = list.joinToString(" ") }.joinToString("") { "$it;" }
        c.hallPrefs().edit().putString("floors", Hall.config).apply()
    }
    fun saveYouth(set: Set<Int>) {
        Hall.youth = young.toMutableList().also { it[f - 1] = set }.joinToString("") { it.sorted().joinToString(" ") + ";" }
        c.hallPrefs().edit().putString("youth", Hall.youth).apply()
    }

    Text("أضف طاولة حسب عدد كراسيها:")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(2, 4, 6, 8).forEach { n -> Btn("+ $n", Free, Modifier.weight(1f)) { val used = (1..chairs.size).map { Hall.num("$f-$it") }
            val next = chairs.size + 1
            Hall.setNum(c, "$f-$next", if (next in used) used.max() + 1 else next)
            saveChairs(chairs + n); picked = next } }
    }
    chairs.indices.chunked(4).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            row.forEach { i ->
                val t = i + 1
                TableShape(Hall.num("$f-$t"), chairs[i], if (t in mine) "شباب" else "عوائل", "",
                    if (picked == t) Coming else if (t in mine) Color(0xFF0369A1) else Color(0xFF7C3AED), Modifier.weight(1f)) { picked = t }
            }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    val t = picked?.takeIf { it <= chairs.size } ?: return
    Text("طاولة ${Hall.num("$f-$t")}", style = MaterialTheme.typography.titleMedium)
    var number by remember(t, Hall.nums) { mutableStateOf("${Hall.num("$f-$t")}") }
    NumberField(number, "رقم الطاولة") { number = it.take(4) }
    val wanted = number.toIntOrNull() ?: 0
    val taken = chairs.indices.any { it + 1 != t && Hall.num("$f-${it + 1}") == wanted }
    if (taken) Text("هذا الرقم مستعمل في هذا الطابق", color = Busy)
    Btn("حفظ الرقم", Free, Modifier.fillMaxWidth(), enabled = wanted > 0 && !taken) { Hall.setNum(c, "$f-$t", wanted) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton({ if (chairs[t - 1] > 1) saveChairs(chairs.toMutableList().also { it[t - 1]-- }) }) { Text("−", fontSize = 22.sp) }
        Text("${chairs[t - 1]} كراسي", fontSize = 18.sp)
        FilledTonalButton({ if (chairs[t - 1] < 20) saveChairs(chairs.toMutableList().also { it[t - 1]++ }) }) { Text("+", fontSize = 22.sp) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(t !in mine, { saveYouth(mine - t) }, { Text("عوائل") })
        FilterChip(t in mine, { saveYouth(mine + t) }, { Text("شباب") })
    }
    // الحذف يغيّر أرقام ما بعدها، فلا يُسمح به وهي مستعملة
    val inUse = (Hall.busy + Hall.prep + Hall.coming.keys + Hall.calls).any { it.startsWith("$f-") && it.substringAfter("-").toInt() >= t }
    if (inUse) Text("للحذف فرّغ هذه الطاولة وما بعدها أولاً", style = MaterialTheme.typography.bodySmall)
    else TextButton({
        saveYouth(mine.filter { it != t }.map { if (it > t) it - 1 else it }.toSet())
        // تثبيت أرقام الطابق قبل الحذف حتى لا تتغير أرقام الطاولات الباقية
        chairs.indices.forEach { Hall.setNum(c, "$f-${it + 1}", Hall.num("$f-${it + 1}")) }
        Hall.saveNums(c, shiftMap(Hall.nums, f, t))
        Hall.map = shiftMap(Hall.map, f, t)
        c.hallPrefs().edit().putString("map", Hall.map).apply()
        saveChairs(chairs.filterIndexed { i, _ -> i != t - 1 })
        picked = null
    }) { Text("🗑 حذف الطاولة") }
}

// بعد حذف طاولة تنزاح أرقام ما بعدها في الخريطة
private fun shiftMap(map: String, floor: Int, removed: Int) = map.split(",").filter { it.isNotEmpty() }.mapNotNull { e ->
    val id = e.substringAfter("-").substringBefore("=")
    val n = id.toIntOrNull()
    if (!e.startsWith("$floor-") || n == null || n < removed) e
    else if (n == removed) null else "$floor-${n - 1}=${e.substringAfter("=")}"
}.joinToString(",")

// مدة الجلوس التي يُبنى عليها وقت الانتظار
@Composable
private fun AverageCard() {
    val c = LocalContext.current
    var confirmReset by remember { mutableStateOf(false) }
    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("تصفير سجل الجلوس؟") },
        text = { Text("تُحذف المدد المسجلة، ويعود المتوسط 45 دقيقة حتى تتجمع جلسات جديدة.") },
        confirmButton = { TextButton({ Hall.resetHistory(c); confirmReset = false }) { Text("تصفير") } },
        dismissButton = { TextButton({ confirmReset = false }) { Text("رجوع") } })
    SetupCard("⏱ مدة الجلوس: ${Hall.average()} دقيقة") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(Hall.fixedAvg == 0, { Hall.setAverage(c, 0) }, { Text("تلقائي") })
            FilterChip(Hall.fixedAvg > 0, { if (Hall.fixedAvg == 0) Hall.setAverage(c, 45) }, { Text("يدوي") })
        }
        if (Hall.fixedAvg > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ Hall.setAverage(c, maxOf(Hall.fixedAvg - 5, 10)) }) { Text("−", fontSize = 22.sp) }
            Text("${Hall.fixedAvg} دقيقة", fontSize = 18.sp)
            FilledTonalButton({ Hall.setAverage(c, minOf(Hall.fixedAvg + 5, 240)) }) { Text("+", fontSize = 22.sp) }
        } else {
            Text("محسوب من ${Hall.history.size} جلسة")
            if (Hall.history.isNotEmpty()) TextButton({ confirmReset = true }) { Text("تصفير السجل") }
        }
    }
}

@Composable
private fun SetupCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), shadowElevation = 4.dp) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun FloorChips(count: Int, selected: Int, all: Boolean = true, pick: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ((if (all) 0 else 1)..count).forEach { n -> FilterChip(selected == n, { pick(n) }, { Text(if (n == 0) "كل الطوابق" else "طابق $n") }) }
    }
}

// سطح مجسم: حافة سفلية داكنة وتدرج علوي فاتح، ويهبط عند الضغط
@Composable
private fun Raised(color: Color, modifier: Modifier, shape: Shape = RoundedCornerShape(16.dp), onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val press = if (onClick == null) Modifier else Modifier.clickable(source, LocalIndication.current, onClick = onClick)
    Box(modifier.padding(top = if (pressed) 4.dp else 0.dp).shadow(if (pressed) 1.dp else 6.dp, shape).clip(shape)
        .background(lerp(color, Color.Black, .35f)).then(press).padding(bottom = if (pressed) 1.dp else 5.dp)) {
        Column(Modifier.fillMaxWidth().clip(shape).background(Brush.verticalGradient(listOf(lerp(color, Color.White, .18f), color)))
            .padding(vertical = 8.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, content = content)
    }
}

@Composable
private fun Stat(label: String, count: Int, color: Color, modifier: Modifier) = Raised(color, modifier) {
    Text("$count", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    Text(label, color = Color.White, fontSize = 12.sp)
}

private const val COLS = 4

// موضع العنصر بوحدات عرض الخريطة 1000 (x من اليسار). len طول الجدار فقط
private data class Item(val x: Int, val y: Int, val len: Int = 500, val scale: Int = 100, val rot: Int = 0)
private const val TW = 250
private const val TH = 300

private fun sizeOf(id: String, it: Item, chairs: List<Int>): Pair<Int, Int> = when (id.first()) {
    'H' -> it.len to 90
    'V' -> 90 to it.len
    'D', 'W' -> TW to 150
    'K' -> 500 to TH
    else -> {
        val w = TW * span(id, chairs) * it.scale / 100
        val h = TH * it.scale / 100
        if (it.rot % 180 == 90) h to w else w to h
    }
}

// متجاورتان: المسافة بينهما صغيرة ولا يفصلهما جدار
private fun touches(map: String, floor: Int, chairs: List<Int>, i: Int, j: Int): Boolean {
    val all = layout(map, floor, chairs)
    fun rect(id: String) = all.getValue(id).let { p -> sizeOf(id, p, chairs).let { (w, h) -> intArrayOf(p.x, p.y, p.x + w, p.y + h) } }
    val a = rect("$i"); val b = rect("$j")
    val dx = maxOf(a[0], b[0]) - minOf(a[2], b[2])
    val dy = maxOf(a[1], b[1]) - minOf(a[3], b[3])
    val near = (dy < 0 && dx <= 120) || (dx < 0 && dy <= 120)
    val walled = all.keys.filter { it.first() == 'H' || it.first() == 'V' }.any { id ->
        val w = rect(id)
        val cx = (w[0] + w[2]) / 2; val cy = (w[1] + w[3]) / 2
        if (id.first() == 'V') cx in minOf(a[0] + a[2], b[0] + b[2]) / 2..maxOf(a[0] + a[2], b[0] + b[2]) / 2 && w[1] < minOf(a[3], b[3]) && w[3] > maxOf(a[1], b[1])
        else cy in minOf(a[1] + a[3], b[1] + b[3]) / 2..maxOf(a[1] + a[3], b[1] + b[3]) / 2 && w[0] < minOf(a[2], b[2]) && w[2] > maxOf(a[0], b[0])
    }
    return near && !walled
}
private val Prep = Color(0xFF7C3AED)
private val Booked = Color(0xFF0369A1)
private fun span(id: String, chairs: List<Int>) = if ((id.toIntOrNull()?.let { chairs.getOrNull(it - 1) } ?: 0) >= 6) 2 else 1

// المحفوظة أولاً (والقديمة برقم الخانة تُحوَّل)، ثم توضع بقية الطاولات في أول مكان فارغ
private fun layout(map: String, floor: Int, chairs: List<Int>): Map<String, Item> {
    val result = mutableMapOf<String, Item>()
    map.split(",").filter { it.startsWith("$floor-") && "=" in it }.forEach { e ->
        val id = e.substringAfter("-").substringBefore("=")
        val n = id.toIntOrNull()
        if (n != null && n !in 1..chairs.size) return@forEach
        val v = e.substringAfter("=").split(":").mapNotNull { it.toIntOrNull() }
        if (v.size >= 2) result[id] = Item(v[0], v[1], v.getOrElse(2) { 500 }, v.getOrElse(3) { 100 }, v.getOrElse(4) { 0 })
        else if (v.size == 1) result[id] = Item(maxOf(1000 - v[0] % COLS * TW - TW * span(id, chairs), 0), v[0] / COLS * TH)
    }
    (1..chairs.size).map { "$it" }.filter { it !in result }.forEach { id ->
        val w = TW * span(id, chairs)
        var cell = 0
        while (true) {
            val x = 1000 - cell % COLS * TW - w
            val y = cell / COLS * TH
            if (x >= 0 && result.none { (o, p) -> sizeOf(o, p, chairs).let { (ow, oh) ->
                    x < p.x + ow && p.x < x + w && y < p.y + oh && p.y < y + TH } }) { result[id] = Item(x, y); break }
            cell++
        }
    }
    return result
}

@Composable
private fun MapGrid(items: Map<String, Item>, chairs: List<Int>, spare: Int = 0,
                    overlay: @Composable BoxScope.(String) -> Unit = {},
                    item: @Composable BoxScope.(String, Modifier) -> Unit) {
    val height = (items.maxOfOrNull { (id, p) -> p.y + sizeOf(id, p, chairs).second } ?: TH) + spare
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val u = maxWidth / 1000 // بعرض الشاشة دائماً حتى لا تُقص الطاولة الطرفية
        val base = 360.dp / 1000
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Box(Modifier.size(u * 1000, u * height), contentAlignment = AbsoluteAlignment.TopLeft) {
                // الجدران تحت الطاولات
                items.entries.sortedBy { it.key.first().isDigit() }.forEach { (id, p) ->
                    val (w, h) = sizeOf(id, p, chairs)
                    key(id) {
                        Box(Modifier.absoluteOffset(u * p.x, u * p.y).size(u * w, u * h), contentAlignment = Alignment.Center) {
                            // الطاولة تُرسم بحجمها الأصلي ثم تُكبَّر وتُدار، والسحب يبقى خارج التحويل
                            if (id.first().isDigit()) Box(Modifier.requiredSize(base * (TW * span(id, chairs)), base * TH)
                                .graphicsLayer { val k = p.scale / 100f * (u / base); scaleX = k; scaleY = k; rotationZ = p.rot.toFloat() }) {
                                item(id, Modifier.fillMaxSize())
                            } else item(id, Modifier.fillMaxSize())
                            overlay(id)
                        }
                    }
                }
            }
        }
    }
}

// دائرية لكرسيين، مربعة حتى خمسة، وعريضة من ستة فأكثر
@Composable
private fun TableShape(number: Int, chairs: Int, status: String, section: String, color: Color, modifier: Modifier, big: Boolean = false, onClick: () -> Unit) {
    // حجم الطاولة ثابت، فلا يكبر خطها مع إعداد الخط وإلا انقص الكلام من الأسفل
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, 1f))) {
    Box(modifier.heightIn(min = if (big) 100.dp else 84.dp), contentAlignment = Alignment.Center) {
        val size = if (chairs >= 6) Modifier.fillMaxWidth() else Modifier.widthIn(max = if (big) 96.dp else 80.dp).fillMaxWidth()
        Box(size.drawBehind { drawChairs(chairs, color) }.padding(8.dp)) {
        Raised(color, Modifier.fillMaxWidth(), if (chairs <= 2) CircleShape else RoundedCornerShape(12.dp), onClick) {
            Text("$number", color = Color.White, fontSize = if (big) 22.sp else 20.sp, lineHeight = if (big) 1.15.em else 1.2.em, fontWeight = FontWeight.Bold)
            if (status.isNotEmpty()) Text(status, color = Color.White, fontSize = if (big) 13.sp else 11.sp, lineHeight = if (big) 1.2.em else 1.35.em, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(when (chairs) { 1 -> "كرسي"; 2 -> "كرسيان"; in 3..10 -> "$chairs كراسي"; else -> "$chairs كرسي" },
                color = Color.White, fontSize = 12.sp, lineHeight = if (big) 1.2.em else 1.35.em, fontWeight = FontWeight.Bold, maxLines = 1)
            if (section.isNotEmpty()) Text(section.trim(), color = Color.White, fontSize = if (big) 12.sp else 10.sp, lineHeight = if (big) 1.2.em else 1.35.em, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        }
    }
    }
}

// كرسيان على الجانبين، وحتى خمسة على الجهات الأربع، وأكثر من ذلك نصف فوق ونصف تحت
private fun DrawScope.drawChairs(count: Int, color: Color) {
    val thick = 6.dp.toPx()
    val long = 18.dp.toPx()
    fun chair(x: Float, y: Float, w: Float, h: Float) =
        drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(thick / 2))
    fun row(n: Int, y: Float) {
        val slot = size.width / n
        val w = minOf(long, slot * .7f)
        repeat(n) { chair(slot * it + (slot - w) / 2, y, w, thick) }
    }
    fun side(x: Float) = chair(x, (size.height - long) / 2, thick, long)
    if (count <= 2) {
        side(0f)
        if (count == 2) side(size.width - thick)
    } else if (count <= 5) {
        row(if (count == 5) 2 else 1, 0f)
        row(1, size.height - thick)
        side(0f)
        if (count >= 4) side(size.width - thick)
    } else {
        row((count + 1) / 2, 0f)
        row(count / 2, size.height - thick)
    }
}

@Composable
private fun Marker(id: String, modifier: Modifier, selected: Boolean = false) {
    val kind = id.first()
    if (kind == 'H' || kind == 'V') {
        Box(modifier, contentAlignment = Alignment.Center) {
            Box((if (kind == 'H') Modifier.fillMaxWidth().height(10.dp) else Modifier.fillMaxHeight().width(10.dp))
                .clip(RoundedCornerShape(3.dp)).background(if (selected) Color(0xFFEA580C) else Color(0xFF334155)))
        }
        return
    }
    Box(modifier.padding(2.dp).clip(RoundedCornerShape(8.dp))
        .background(when (kind) { 'D' -> Color(0xFF92400E); 'K' -> Color(0xFF78716C); else -> Color(0xFF0369A1) }),
        contentAlignment = Alignment.Center) {
        Text((if (selected) "✋ " else "") + when (kind) { 'D' -> "🚪 مدخل"; 'K' -> "🍳 المطبخ"; else -> "🪟 شباك" },
            color = Color.White, fontSize = 12.sp)
    }
}

// ترتيب الخريطة: اسحب أي عنصر بإصبعك إلى مكانه
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MapEditor() {
    val c = LocalContext.current
    val floors = parse(Hall.config)
    if (floors.isEmpty()) return
    var floor by remember { mutableIntStateOf(1) }
    var picked by remember { mutableStateOf<String?>(null) }
    val f = floor.coerceAtMost(floors.size)
    val chairs = floors[f - 1]
    var items by remember(f, Hall.map, Hall.config) { mutableStateOf(layout(Hall.map, f, chairs)) }
    fun save(new: Map<String, Item>) {
        val others = Hall.map.split(",").filter { it.isNotEmpty() && !it.startsWith("$f-") }
        Hall.map = (others + new.map { (id, p) -> "$f-$id=${p.x}:${p.y}:${p.len}:${p.scale}:${p.rot}" }).joinToString(",")
        c.hallPrefs().edit().putString("map", Hall.map).apply()
    }
    fun add(prefix: String) {
        val id = if (prefix == "D" || prefix == "K") prefix else "$prefix${(1..99).first { "$prefix$it" !in items }}"
        if (id !in items) save(items + (id to Item(250, items.maxOfOrNull { (o, p) -> p.y + sizeOf(o, p, chairs).second } ?: 0)))
        picked = id
    }
    Text("اسحب العنصر بإصبعك إلى مكانه")
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..floors.size).forEach { n -> FilterChip(f == n, { floor = n; picked = null }, { Text("طابق $n") }) }
    }
    FlowRow {
        listOf("H" to "+ جدار أفقي", "V" to "+ جدار عمودي", "K" to "+ مطبخ", "D" to "+ مدخل", "W" to "+ شباك")
            .forEach { (p, label) -> TextButton({ add(p) }) { Text(label) } }
    }
    // صف أزرار واحد ظاهر دائماً، حتى لا تقفز الخريطة عند تحديد عنصر
    val sel = picked?.takeIf { it in items }
    val isTable = sel?.first()?.isDigit() == true
    val isWall = sel?.first() == 'H' || sel?.first() == 'V'
    fun change(edit: (Item) -> Item) {
        val id = sel ?: return
        val p = edit(items.getValue(id))
        save(items + (id to p.copy(x = p.x.coerceIn(0, maxOf(1000 - sizeOf(id, p, chairs).first, 0)))))
    }
    FlowRow {
        TextButton({ change { it.copy(scale = (it.scale + 10).coerceAtMost(150)) } }, enabled = isTable) { Text("➕ تكبير") }
        TextButton({ change { it.copy(scale = (it.scale - 10).coerceAtLeast(30)) } }, enabled = isTable) { Text("➖ تصغير") }
        TextButton({ change { it.copy(rot = (it.rot + 45) % 360) } }, enabled = isTable) { Text("⟳ تدوير") }
        TextButton({ change { it.copy(scale = 100, rot = 0) } }, enabled = isTable) { Text("الأصلي") }
        TextButton({ change { it.copy(len = (it.len + 100).coerceAtMost(1000)) } }, enabled = isWall) { Text("أطول") }
        TextButton({ change { it.copy(len = (it.len - 100).coerceAtLeast(200)) } }, enabled = isWall) { Text("أقصر") }
        // كل طاولات الطابق دفعة واحدة
        fun all(step: Int) = save(items.mapValues { (id, p) -> if (id.first().isDigit()) p.copy(scale = (p.scale + step).coerceIn(30, 150)) else p })
        TextButton({ all(-10) }) { Text("➖ تصغير الكل") }
        TextButton({ all(10) }) { Text("➕ تكبير الكل") }
        TextButton({ sel?.let { save(items - it) }; picked = null }, enabled = sel != null && !isTable) { Text("حذف") }
    }
    MapGrid(items, chairs, spare = TH, overlay = { id ->
        // طبقة شفافة تلتقط السحب واللمس
        Box(Modifier.matchParentSize()
            .pointerInput(id, f, Hall.map, Hall.config) {
                var x = 0f; var y = 0f; var unit = 1f
                detectDragGestures(
                    onDragStart = {
                        picked = id
                        val p = items.getValue(id)
                        x = p.x.toFloat(); y = p.y.toFloat()
                        unit = size.width.toFloat() / sizeOf(id, p, chairs).first
                    },
                    onDragEnd = {
                        val p = items.getValue(id)
                        save(items + (id to p.copy(x = (p.x + 12) / 25 * 25, y = (p.y + 12) / 25 * 25)))
                    },
                    onDragCancel = { items = layout(Hall.map, f, chairs) }
                ) { change, drag ->
                    change.consume()
                    val p = items.getValue(id)
                    x = (x + drag.x / unit).coerceIn(0f, (1000 - sizeOf(id, p, chairs).first).toFloat())
                    y = (y + drag.y / unit).coerceIn(0f, 4000f)
                    items = items + (id to p.copy(x = x.toInt(), y = y.toInt()))
                }
            }
            .clickable(remember { MutableInteractionSource() }, indication = null) { picked = id })
    }) { id, cell ->
        val t = id.toIntOrNull()
        if (t == null) Marker(id, cell, picked == id)
        else TableShape(Hall.num("$f-$t"), chairs[t - 1], if (picked == id) "✋ محددة" else "", "", Color(0xFF475569), cell) {}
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
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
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
            var fails = 0
            var connected = false
            var misses = 0
            var reminded = setOf<String>()
            while (true) {
                val prefs = hallPrefs()
                var now: Set<String>? = null
                var reply: List<String>? = null
                if (prefs.getBoolean("floorMode", false) && floorAllowed()) {
                    val mine = prefs.getInt("myFloor", 0)
                    reply = send(prefs.getString("hostIp", "")!!, "${prefs.getString("hostCode", "")}|GET|-")
                    val manager = getSystemService(NotificationManager::class.java)
                    // يعمل والشاشة مغلقة أيضاً؛ المحاولة التالية تستعمل العنوان الجديد
                    if (reply == null) { if (misses++ % 5 == 0 && !prefs.getBoolean("ipFixed", false)) findHost(prefs.getString("hostCode", "")!!)?.let { prefs.edit().putString("hostIp", it).apply() } }
                    else misses = 0
                    if (reply != null) { connected = true; fails = 0; manager.cancel(999) }
                    // بعد ثلاث محاولات فاشلة، ثم يتكرر ما دام الانقطاع مستمراً
                    else if (connected && ++fails >= 3 && (fails - 3) % 10 == 0) {
                        manager.cancel(999)
                        manager.notify(999, note("نداء", "⚠️ انقطع الاتصال بالاستقبال", 4))
                        val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                        if (!soundMuted()) tone.startTone(ToneGenerator.TONE_SUP_ERROR, 2000)
                        launch { delay(2500); tone.release() }
                    }
                    now = reply?.getOrNull(4)?.split(",")?.filter { "=" in it && it.startsWith("$mine-") }?.toSet()
                } else {
                    Hall.start(this@AlertService)
                    now = Hall.calls.toSet()
                }
                if (now != null) {
                    (now - seen).forEach { item ->
                        val (f, t) = item.substringBefore("=").split("-")
                        val title = if ("=" in item) "🚶 دور ${item.substringAfter("=")} قادم · طابق $f طاولة ${Hall.num(item.substringBefore("="))}"
                            else "🔔 طابق $f طاولة ${Hall.num(item.substringBefore("="))} يطلب ضيوفاً"
                        getSystemService(NotificationManager::class.java).notify(item.hashCode(), note("نداء", title, 4))
                        alertSound()
                    }
                    seen = now
                }
                // تنبيه الحجز قبل ربع ساعة، مرة واحدة لكل طاولة
                val floor = prefs.getBoolean("floorMode", false)
                val soon: Map<String, Int>? = if (floor) reply?.getOrNull(8)?.split(",")?.filter { "=" in it }
                    ?.associate { it.substringBefore("=") to (it.substringAfter("=").toIntOrNull() ?: 0) }
                    ?.filterKeys { it.startsWith("${prefs.getInt("myFloor", 0)}-") }
                else Hall.booked.values.map { it.first }.distinct().mapNotNull { k -> Hall.booking(k)?.let { k to Hall.minutesTo(it.value.second) } }.toMap()
                if (soon != null) {
                    val due = soon.filterValues { it in 0..15 }
                    (due.keys - reminded).forEach { key ->
                        val (f, t) = key.split("-")
                        getSystemService(NotificationManager::class.java).notify("book$key".hashCode(),
                            note("نداء", "🗓 حجز بعد ${due[key]} د · طابق $f طاولة ${Hall.num(key)}", 4))
                        val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                        if (!soundMuted()) tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 1000)
                        launch { delay(1500); tone.release() }
                    }
                    reminded = due.keys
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
