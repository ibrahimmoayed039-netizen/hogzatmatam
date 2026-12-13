package com.example.queue

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File

// شعار المطعم: يُنسخ إلى ذاكرة التطبيق الداخلية فيبقى حتى لو حُذفت الصورة الأصلية
var LOGO by mutableStateOf<ImageBitmap?>(null)

// صورة الواجهة الكاملة (خلفية الشاشة الافتتاحية)
var COVER by mutableStateOf<ImageBitmap?>(null)

private fun Context.logoFile() = File(filesDir, "logo.png")
private fun Context.coverFile() = File(filesDir, "cover.jpg")

fun Context.loadLogo() {
    LOGO = logoFile().takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }
    COVER = coverFile().takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }
}

// يصغّر الصورة إلى 1024 بكسل كحد أقصى ويحفظها PNG (يحافظ على الشفافية)
fun Context.saveLogo(uri: Uri): Boolean = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }!!
    logoFile().outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    loadLogo()
    true
} catch (e: Exception) {
    false
}

fun Context.removeLogo() {
    logoFile().delete()
    LOGO = null
}

// صورة الواجهة: تُصغَّر إلى 1920 بكسل كحد أقصى وتُحفظ JPEG لتخفيف الحجم
fun Context.saveCover(uri: Uri): Boolean = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1920) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }!!
    coverFile().outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    loadLogo()
    true
} catch (e: Exception) {
    false
}

fun Context.removeCover() {
    coverFile().delete()
    COVER = null
}
