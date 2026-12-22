package com.example.queue

import android.content.*
import android.net.Uri
import android.widget.Toast

const val COUNTRY_CODE = "964" // العراق
var GRACE_MINUTES = 5

var QUICK_COUNTS = "1 2 4 6"

// يقبل الأرقام العربية وأي فاصل بينها
fun parseCounts(s: String) = s.map { it.digitToIntOrNull()?.toString() ?: " " }.joinToString("")
    .split(" ").mapNotNull { it.toIntOrNull() }.filter { it in 1..30 }.distinct().sorted().take(12)

// نص الرسالة الافتراضي. المتغيرات: {المطعم} {الرقم} {المهلة} {الاسم}
const val DEFAULT_RESTAURANT = "مطعم خطّار"
const val DEFAULT_MSG = "نورتونا وشرفتمونا في {المطعم}، نتمنى لكم وقتاً ممتعاً وتجربة تليق بكم.\nمكانكم جاهز! رقم دوركم {الرقم}، يرجى الحضور خلال {المهلة} دقائق.\nنعتذر عن دقائق الانتظار ونقدّر صبركم، فحرصنا دائماً أن نقدّم لكم أطباقنا بأفضل جودة. شكراً لثقتكم بنا، وبالعافية مقدماً."

// نص الرسالة الذي يعدّله المدير (فارغ = الافتراضي)
var MSG_TEMPLATE = DEFAULT_MSG

// يبني الرسالة من النص المحفوظ. إن كان اسم المطعم فارغاً تُحذف عبارة "في {المطعم}" أو "{المطعم}"
fun buildMessage(template: String, restaurant: String, number: Int, name: String): String {
    val t = template.ifBlank { DEFAULT_MSG }
    val r = restaurant.trim()
    val withName = if (r.isEmpty()) t.replace(" في {المطعم}", "").replace("{المطعم}", "") else t.replace("{المطعم}", r)
    return withName.replace("{الرقم}", "$number").replace("{المهلة}", "$GRACE_MINUTES")
        .replace("{الاسم}", name.trim())
}

private fun message(t: Ticket) = buildMessage(MSG_TEMPLATE, RESTAURANT, t.number, t.name)

fun intl(phone: String) = when {
    phone.startsWith("00") -> phone.drop(2)
    phone.startsWith("0") -> COUNTRY_CODE + phone.drop(1)
    phone.length == 10 && phone.startsWith("7") -> COUNTRY_CODE + phone
    else -> phone
}

private fun Context.open(i: Intent) = try { startActivity(i) } catch (e: ActivityNotFoundException) {
    Toast.makeText(this, "لا يوجد تطبيق مناسب", Toast.LENGTH_LONG).show()
}

fun Context.whatsapp(t: Ticket) = open(Intent(Intent.ACTION_VIEW,
    Uri.parse("https://wa.me/${intl(t.phone)}?text=${Uri.encode(message(t))}")))

fun Context.sms(t: Ticket) = open(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${t.phone}"))
    .putExtra("sms_body", message(t)))

// رسالة وقت الانتظار المتوقع
fun Context.sendWait(t: Ticket, minutes: Int, viaWhatsapp: Boolean) {
    val place = RESTAURANT.trim().let { if (it.isEmpty()) "" else " في $it" }
    val wait = if (minutes == 0) "طاولتكم متاحة قريباً جداً." else "مدة الانتظار المتوقعة نحو $minutes دقيقة (تقديرية)."
    val text = "أهلاً بكم$place. رقم دوركم ${t.number}. $wait سنبلغكم عند جاهزية مكانكم."
    open(if (viaWhatsapp) Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${intl(t.phone)}?text=${Uri.encode(text)}"))
        else Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${t.phone}")).putExtra("sms_body", text))
}

// يفتح تطبيق الاتصال بالرقم جاهزاً (لا يحتاج صلاحية، والموظف يضغط اتصال بنفسه)
fun Context.dial(t: Ticket) = open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${t.phone}")))
