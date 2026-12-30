import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.aistudio.zupzup.kprxvm"
    minSdk = 24
    targetSdk = 37
    versionCode = 1
    versionName = "1.0.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  androidResources {
    noCompress += "bin"
  }
}

abstract class EncryptGameAssetsTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val inputDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputAssetsDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputKotlinDir: DirectoryProperty

  @TaskAction
  fun run() {
    val srcRoot = inputDir.get().asFile
    val outAssets = outputAssetsDir.get().asFile
    val outKotlin = outputKotlinDir.get().asFile

    outAssets.deleteRecursively()
    outAssets.mkdirs()
    outKotlin.deleteRecursively()
    outKotlin.mkdirs()

    val rng = SecureRandom()
    val rawKey = ByteArray(32).also { rng.nextBytes(it) }
    val mask = ByteArray(32).also { rng.nextBytes(it) }
    val maskedKey = ByteArray(32) { i -> (rawKey[i].toInt() xor mask[i].toInt()).toByte() }
    val keySpec = SecretKeySpec(rawKey, "AES")

    val files = srcRoot.walkTopDown()
      .filter { it.isFile }
      .sortedBy { it.relativeTo(srcRoot).invariantSeparatorsPath }
      .toList()

    val mappingLines = mutableListOf<String>()
    val sha256 = MessageDigest.getInstance("SHA-256")

    files.forEachIndexed { index, file ->
      val relPath = file.relativeTo(srcRoot).invariantSeparatorsPath
      val opaqueName = "p${index}.bin"

      val compressed = ByteArrayOutputStream().use { baos ->
        GZIPOutputStream(baos).use { gzip ->
          gzip.write(file.readBytes())
        }
        baos.toByteArray()
      }

      val iv = ByteArray(12).also { rng.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
      val ciphertext = cipher.doFinal(compressed)

      val outFile = File(outAssets, opaqueName)
      outFile.outputStream().use { out ->
        out.write(iv)
        out.write(ciphertext)
      }

      sha256.reset()
      val digest = sha256.digest(relPath.toByteArray(Charsets.UTF_8))
      val hashHex = digest.take(12).joinToString("") { "%02x".format(it) }
      mappingLines += "    \"$hashHex\" to \"$opaqueName\","
    }

    val vaultFile = File(outKotlin, "com/example/vault/AssetVault.kt")
    vaultFile.parentFile.mkdirs()

    fun ByteArray.toKotlinLiteral(): String =
      joinToString(", ") { "(${it.toInt()}).toByte()" }

    vaultFile.writeText(
      """
      package com.example.vault

      import android.content.Context
      import java.io.ByteArrayInputStream
      import java.io.ByteArrayOutputStream
      import java.io.InputStream
      import java.security.MessageDigest
      import java.util.zip.GZIPInputStream
      import javax.crypto.Cipher
      import javax.crypto.spec.GCMParameterSpec
      import javax.crypto.spec.SecretKeySpec

      /**
       * Auto-generated build-time vault that decrypts obfuscated binary game assets
       * purely in memory so raw HTML/JS files are never stored inside the APK.
       */
      object AssetVault {
        private val shardA = byteArrayOf(${maskedKey.toKotlinLiteral()})
        private val shardB = byteArrayOf(${mask.toKotlinLiteral()})

        private val entries: Map<String, String> = mapOf(
      ${mappingLines.joinToString("\n")}
        )

        fun openDecryptedAsset(context: Context, virtualPath: String): InputStream? {
          val normalized = virtualPath.replace('\\', '/').trimStart('/')
          val keyHash = hashKey(normalized)
          val opaqueName = entries[keyHash] ?: return null
          val encrypted = context.assets.open(opaqueName).use { it.readBytes() }
          if (encrypted.size <= 12) return null

          val iv = encrypted.copyOfRange(0, 12)
          val cipherBytes = encrypted.copyOfRange(12, encrypted.size)
          val keyBytes = ByteArray(shardA.size) { i ->
            (shardA[i].toInt() xor shardB[i].toInt()).toByte()
          }

          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, iv)
          )
          val compressed = cipher.doFinal(cipherBytes)
          keyBytes.fill(0)

          val plain = GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
            val out = ByteArrayOutputStream()
            gzip.copyTo(out)
            out.toByteArray()
          }
          return ByteArrayInputStream(plain)
        }

        private fun hashKey(path: String): String {
          val digest = MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
          val sb = StringBuilder(24)
          for (i in 0 until 12) {
            sb.append(String.format("%02x", digest[i]))
          }
          return sb.toString()
        }
      }
      """.trimIndent() + "\n"
    )
  }
}

val encryptGameAssets = tasks.register<EncryptGameAssetsTask>("encryptGameAssets") {
  inputDir.set(layout.projectDirectory.dir("protected_assets"))
  outputAssetsDir.set(layout.buildDirectory.dir("generated/protected_assets"))
  outputKotlinDir.set(layout.buildDirectory.dir("generated/protected_kotlin"))
}

androidComponents {
  onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
      encryptGameAssets,
      EncryptGameAssetsTask::outputAssetsDir
    )
    variant.sources.kotlin?.addGeneratedSourceDirectory(
      encryptGameAssets,
      EncryptGameAssetsTask::outputKotlinDir
    )
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  implementation(libs.converter.moshi)
  implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  implementation(libs.firebase.appcheck.recaptcha)
  implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}
