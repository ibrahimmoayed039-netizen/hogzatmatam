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

// رسالة ترحيب باسم المطعم (تُحذف جملة الترحيب إن لم يُدخل المدير اسماً)
private fun message(t: Ticket): String {
    val name = RESTAURANT.trim()
    val welcome = if (name.isEmpty()) "أهلاً بك 🌹" else "أهلاً بك في $name 🌹"
    val code = if (t.editCode.isEmpty()) "" else "\nرمز تعديل العدد: ${t.editCode}"
    return "$welcome\nمكانك جاهز! رقم دورك ${t.number}. يرجى الحضور خلال $GRACE_MINUTES دقائق.\nنتشرف بخدمتك.$code"
}

// رسالة تأكيد التسجيل: رقم الدور ورمز التعديل
fun registeredMessage(t: Ticket) =
    "تم تسجيلك. رقم دورك ${t.number}، عدد الأفراد ${t.people}.\nرمز تعديل العدد: ${t.editCode}\nعند تغيّر العدد أعطِ الرمز لموظف الاستقبال."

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

fun Context.sendCode(t: Ticket, viaWhatsapp: Boolean) = open(
    if (viaWhatsapp) Intent(Intent.ACTION_VIEW,
        Uri.parse("https://wa.me/${intl(t.phone)}?text=${Uri.encode(registeredMessage(t))}"))
    else Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${t.phone}")).putExtra("sms_body", registeredMessage(t)))

// يفتح تطبيق الاتصال بالرقم جاهزاً (لا يحتاج صلاحية، والموظف يضغط اتصال بنفسه)
fun Context.dial(t: Ticket) = open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${t.phone}")))
