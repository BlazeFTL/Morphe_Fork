/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// Robolectric parses no APK it did not install, while one for a newer Android is read from its manifest
private const val UNRELEASED_SDK = 9999

/** An APK of [packageName] the app can read, with native code for each of [abis]. */
internal fun apkOf(packageName: String, version: String?, vararg abis: String): ByteArray =
    zipOf(listOf("AndroidManifest.xml" to manifestOf(packageName, version)) + abis.map(::libraryFor))

/** A split archive of [packageName], with the native code for each of [abis] in a module of its own. */
internal fun splitArchiveOf(packageName: String, version: String?, vararg abis: String): ByteArray =
    zipOf(
        listOf("base.apk" to apkOf(packageName, version)) +
                abis.map { "split_config.${it.replace('-', '_')}.apk" to zipOf(listOf(libraryFor(it))) }
    )

private fun libraryFor(abi: String) = "lib/$abi/a.so" to byteArrayOf(1)

private fun manifestOf(packageName: String, version: String?): ByteArray = AndroidManifestBlock.empty().run {
    this.packageName = packageName
    setVersionCode(1)
    version?.let { versionName = it }
    minSdkVersion = UNRELEASED_SDK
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
