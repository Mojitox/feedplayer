plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.selffeed.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.selffeed.player"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // SMB 直连（Windows 共享 / NAS）：SMB1~SMB3 都能连，自带 NTLM 认证
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
}

/**
 * 仓库是用网页「Upload files」传的：它只覆盖同名文件，不删仓库里多出来的旧文件。
 * 这三个文件早就删了（Pinned 靠 Range/Album，两个 Overlay 靠 VideoRepo.MediaVideo），
 * 只要它们还躺在仓库里，编译就一定会报「Unresolved reference」。
 * 这里在编译任务上按文件名剔掉，仓库里有没有残留都不影响出包。
 * 想彻底干净，去网页上 Delete file 删掉它们，然后这几行也可以一起删。
 */
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    exclude("**/Pinned.kt")
    exclude("**/VideoPickerOverlay.kt")
    exclude("**/ImagePickerOverlay.kt")
}
