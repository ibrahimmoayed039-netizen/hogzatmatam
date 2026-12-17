plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
android {
    namespace = "com.example.queue"
    compileSdk = 36
    // رقم الإصدار = دقائق منذ 1970، فيزيد دائماً ولا يتراجع حتى لو أُعيد إنشاء المستودع (يمنع رفض التحديث الذي يضطر لحذف التطبيق)
    val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
    defaultConfig { applicationId = "com.example.queue"; minSdk = 24; targetSdk = 36; versionCode = (System.currentTimeMillis() / 60000).toInt(); versionName = "1.1.$build" }
    // مفتاح توقيع ثابت: بدونه يولّد كل بناء مفتاحاً جديداً فيرفض أندرويد التحديث فوق النسخة القديمة
    signingConfigs {
        create("fixed") {
            storeFile = file("release-key.jks"); storePassword = "queue123456"
            keyAlias = "queue"; keyPassword = "queue123456"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("fixed") } }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.3")
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
}
