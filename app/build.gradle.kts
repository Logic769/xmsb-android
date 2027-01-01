plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

val apiBaseUrl: String = (project.findProperty("xmsb.apiBaseUrl") as String?)
    ?: "https://logic769.xyz/insight/api/"

// Release 正式签名：四项属性必须全有或全无；推荐写入用户级 gradle.properties 或 CI 受信任注入
val releaseStoreFile = providers.gradleProperty("xmsb.releaseStoreFile").orNull
val releaseStorePassword = providers.gradleProperty("xmsb.releaseStorePassword").orNull
val releaseKeyAlias = providers.gradleProperty("xmsb.releaseKeyAlias").orNull
val releaseKeyPassword = providers.gradleProperty("xmsb.releaseKeyPassword").orNull
val releaseSigningValues = listOf(
    "xmsb.releaseStoreFile" to releaseStoreFile,
    "xmsb.releaseStorePassword" to releaseStorePassword,
    "xmsb.releaseKeyAlias" to releaseKeyAlias,
    "xmsb.releaseKeyPassword" to releaseKeyPassword,
)
val releaseSigningProvided = releaseSigningValues.any { !it.second.isNullOrBlank() }
if (releaseSigningProvided) {
    val missing = releaseSigningValues.filter { it.second.isNullOrBlank() }.map { it.first }
    if (missing.isNotEmpty()) {
        throw GradleException("Release signing properties incomplete; missing: ${missing.joinToString(", ")}")
    }
}

android {
    namespace = "com.xmsb.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xmsb.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 4000002
        versionName = "4.0.0-rc.2"

        buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (releaseSigningProvided) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // 与 IT之家同代（kotlin-tooling-metadata：source/target 21）
    kotlinOptions {
        jvmTarget = "21"
    }

   buildFeatures {
       viewBinding = true
       buildConfig = true
   }

    testOptions {
        animationsDisabled = true
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // IT之家同代 AndroidX（版本见 gradle/libs.versions.toml）
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.savedstate.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.startup.runtime)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.joda.time)
    implementation(libs.coil)

    // IT之家同栈第三方（开源）：Flexbox 3.0.0（Google Maven）/ Lottie 6.4.0（Maven Central）/ androidx.interpolator（FastOutSlowIn）
    implementation(libs.flexbox)
    implementation(libs.lottie)
    implementation(libs.androidx.interpolator)
    implementation(libs.flyco.tablayout)
    implementation(libs.androidx.viewpager)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
