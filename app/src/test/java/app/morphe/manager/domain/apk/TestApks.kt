/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import app.morphe.patcher.apk.ApkManifest
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowApplicationPackageManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * An APK of [packageName] for Android [minSdk] and newer, with native code for each of [abis].
 * [ShadowApkReader] reads it as signed by [signer], and as unsigned without one.
 */
internal fun apkOf(
    packageName: String,
    version: String?,
    vararg abis: String,
    minSdk: Int = 21,
    signer: String? = null
): ByteArray = zipOf(
    listOf(MANIFEST to manifestOf(packageName, version, minSdk)) + abis.map(::libraryFor) +
            listOfNotNull(signer?.let { SIGNER to it.toByteArray() })
)

/** A split archive of [packageName], with the native code for each of [abis] in a module of its own. */
internal fun splitArchiveOf(packageName: String, version: String?, vararg abis: String, minSdk: Int = 21): ByteArray =
    zipOf(
        listOf("base.apk" to apkOf(packageName, version, minSdk = minSdk)) +
                abis.map { "split_config.${it.replace('-', '_')}.apk" to zipOf(listOf(libraryFor(it))) }
    )

/**
 * Reads any APK that runs on this device. Robolectric reads only those it was told of, and keeps the
 * others open, which on Windows holds them in place.
 */
@Implements(className = "android.app.ApplicationPackageManager")
internal class ShadowApkReader : ShadowApplicationPackageManager() {
    @Implementation
    override fun getPackageArchiveInfo(archiveFilePath: String, flags: Int): PackageInfo? {
        val file = File(archiveFilePath)
        val isApk = runCatching { ZipFile(file).use { it.getEntry(MANIFEST) != null } }.getOrDefault(false)
        val manifest = if (isApk) ApkManifest.of(file) else return null
        if ((manifest.minSdkVersion ?: 1) > Build.VERSION.SDK_INT) return null
        return PackageInfo().apply {
            packageName = manifest.packageName
            versionName = manifest.versionName
            longVersionCode = manifest.versionCode ?: 0
            applicationInfo = ApplicationInfo().also { it.packageName = manifest.packageName }
            val signer = ZipFile(file).use { zip -> zip.getEntry(SIGNER)?.let { zip.getInputStream(it).readBytes() } }
            signingInfo = signer?.let(::signingInfoOf)
        }
    }
}

/** What the system tells of a package signed with [certificate]. */
internal fun signingInfoOf(certificate: ByteArray): SigningInfo =
    Shadow.newInstanceOf(SigningInfo::class.java).also {
        shadowOf(it).setSignatures(arrayOf(Signature(certificate)))
    }

private const val MANIFEST = "AndroidManifest.xml"
private const val SIGNER = "META-INF/SIGNER"

private fun libraryFor(abi: String) = "lib/$abi/a.so" to byteArrayOf(1)

private fun manifestOf(packageName: String, version: String?, minSdk: Int): ByteArray =
    AndroidManifestBlock.empty().run {
        this.packageName = packageName
        setVersionCode(1)
        version?.let { versionName = it }
        minSdkVersion = minSdk
        getOrCreateApplicationElement()
        refreshFull()
        bytes
    }

private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().also { out ->
    ZipOutputStream(out).use { zip ->
        entries.forEach { [name, content] ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        }
    }
}.toByteArray()
