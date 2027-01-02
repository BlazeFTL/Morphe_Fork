/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.bundles

import app.morphe.manager.domain.repository.PatchBundleRepository
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import kotlinx.coroutines.flow.first
import java.io.ByteArrayOutputStream
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.reflect.KClass

/** The app the patches of the sources below are for, at the version they name. */
internal const val PATCHED_APP = "com.example.app"
internal const val PATCHED_APP_VERSION = "1.0"

private val compatibility = Compatibility(
    packageName = PATCHED_APP,
    name = "Example",
    targets = listOf(AppTarget(PATCHED_APP_VERSION))
)

/** What a source has for [PATCHED_APP]. */
object FirstPatches {
    @JvmField
    val hideAds = patch(name = "Hide ads") { compatibleWith(compatibility) }

    @JvmField
    val theme = patch(name = "Theme", default = false) {
        compatibleWith(compatibility)
        stringOption(key = "color", required = true)
    }
}

/** What the source of [FirstPatches] has for the app after an update. */
object UpdatedPatches {
    @JvmField
    val hideAds = patch(name = "Hide ads") { compatibleWith(compatibility) }

    @JvmField
    val colors = patch(name = "Colors") { compatibleWith(compatibility) }
}

/** A patch bundle with the patches of [holder], built for the patcher [patcherVersion] where given. */
internal fun bundleOf(holder: KClass<*>, version: String = "1.0.0", patcherVersion: String? = null): ByteArray {
    val manifest = Manifest().apply {
        mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        mainAttributes.putValue("Version", version)
        patcherVersion?.let { mainAttributes.putValue("Patcher-Version", it) }
    }
    return ByteArrayOutputStream().also { out ->
        JarOutputStream(out, manifest).use { jar ->
            fun add(name: String, content: ByteArray) {
                jar.putNextEntry(ZipEntry(name))
                jar.write(content)
                jar.closeEntry()
            }

            // Only asked to be there, as the class files name the classes, which the test has loaded
            add("classes.dex", byteArrayOf(1))
            val classFile = holder.java.name.replace('.', '/') + ".class"
            add(classFile, holder.java.classLoader!!.getResourceAsStream(classFile)!!.use { it.readBytes() })
        }
    }.toByteArray()
}

/** Adds [bundle] as a source, which is there with its patches once this returns. */
internal suspend fun PatchBundleRepository.addSource(bundle: ByteArray): Int {
    val uid = checkNotNull(createLocal { bundle.inputStream() })
    snapshot.first { uid in it?.info.orEmpty() }
    return uid
}

/** Has [bundle] of [version] take the place of the file of the source [uid], as an update of it does. */
internal suspend fun PatchBundleRepository.updateSource(uid: Int, bundle: ByteArray, version: String) {
    sources.value.single { it.uid == uid }.makeReplaceable()
    replaceLocal(uid) { bundle.inputStream() }
    snapshot.first { it?.info?.get(uid)?.version == version }
}
