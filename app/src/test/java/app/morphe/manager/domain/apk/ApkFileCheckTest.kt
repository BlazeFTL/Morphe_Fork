/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.domain.apk

import android.app.Application
import android.os.Build
import app.morphe.manager.patcher.patch.BundleAppMetadata
import app.morphe.patcher.patch.ApkFileType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val PACKAGE = "com.example.app"

/**
 * The rules that decide whether an APK may be patched unasked. They are the only thing standing
 * between a file handed over by another app and the patcher, so a wrong answer either strands a
 * legitimate download behind a warning or lets a modified APK through unremarked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ShadowApkReader::class])
class ApkFileCheckTest {
    private val declared = setOf("aa", "bb")
    private val current = Build.VERSION_CODES.TIRAMISU
    private val dir = Files.createTempDirectory("morphe-apk-check").toFile()

    private val foreign = ApkProblem.ForeignAbi(apkAbis = listOf("armeabi-v7a"), deviceAbis = listOf("arm64-v8a"))
    private val newerAndroid = Build.VERSION.SDK_INT.let { ApkProblem.NewerAndroid(minSdk = it + 1, deviceSdk = it) }

    private fun check(sdkInt: Int = current, declared: Set<String>? = this.declared, hashes: Set<String>?) =
        apkSignatureProblem(sdkInt, declared) { hashes }

    private fun apk(abi: String) = dir.resolve("$abi.apk").apply { writeBytes(apkOf(PACKAGE, "1.0", abi)) }
    private fun archive(abi: String, minSdk: Int = 21) =
        dir.resolve("$minSdk-$abi.apkm").apply { writeBytes(splitArchiveOf(PACKAGE, "1.0", abi, minSdk = minSdk)) }

    /** What is wrong with [file], where the sources want a full APK and declare its signers. */
    private fun problems(
        file: File,
        packageName: String = PACKAGE,
        isSaved: Boolean = false,
        certificates: suspend () -> Set<String>? = { declared }
    ) = apkFileProblems(
        file = file,
        packageName = packageName,
        expectedPackage = PACKAGE,
        metadata = BundleAppMetadata(
            packageName = PACKAGE,
            displayName = null,
            appIconColor = null,
            apkFileType = ApkFileType.APK_REQUIRED,
            signatures = declared
        ),
        isSaved = isSaved,
        certificates = certificates
    )

    @BeforeTest
    fun setUp() = ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun `an APK as the sources want it raises nothing`() = runBlocking {
        assertEquals(emptyList(), problems(apk("arm64-v8a")).toList())
    }

    @Test
    fun `everything wrong with an APK is asked about in turn`() = runBlocking {
        assertEquals(
            listOf(
                ApkProblem.WrongPackage("com.example.other"),
                foreign,
                newerAndroid,
                ApkProblem.SplitArchive,
                ApkProblem.InvalidSignature(declared, setOf("cc"))
            ),
            problems(archive("armeabi-v7a", newerAndroid.minSdk), packageName = "com.example.other") { setOf("cc") }
                .toList()
        )
    }

    @Test
    fun `an APK is not read past the problem a run stops at`() = runBlocking {
        assertEquals(foreign, problems(apk("armeabi-v7a")) { fail("read before the architecture was settled") }.first())
    }

    @Test
    fun `a saved original is only asked about for what keeps it from this device`() = runBlocking {
        assertEquals(
            listOf(foreign, newerAndroid),
            problems(archive("armeabi-v7a", newerAndroid.minSdk), isSaved = true) { fail("read for a saved original") }
                .toList()
        )
    }

    @Test
    fun `an APK signed with one of the declared certificates is taken as is`() {
        assertNull(check(hashes = setOf("bb")))
    }

    @Test
    fun `an APK signed by anyone else is held back as another signer`() {
        val problem = assertNotNull(check(hashes = setOf("cc")))

        assertEquals(ApkProblem.InvalidSignature(declared, setOf("cc")), problem)
        assertFalse(problem.isBroken)
    }

    @Test
    fun `an archive whose signature does not verify is held back as broken`() {
        assertTrue(assertNotNull(check(hashes = emptySet())).isBroken)
    }

    @Test
    fun `an archive that could not be opened is not held against it`() {
        assertNull(check(hashes = null))
    }

    @Test
    fun `an app no source declares certificates for has nothing to be checked against`() {
        assertNull(check(declared = null, hashes = setOf("cc")))
        assertNull(check(declared = emptySet(), hashes = setOf("cc")))
    }

    @Test
    fun `Android 10 and below cannot read certificates from an archive, so nothing is claimed`() {
        assertNull(check(sdkInt = Build.VERSION_CODES.Q, hashes = setOf("cc")))
        assertNull(check(sdkInt = Build.VERSION_CODES.P, hashes = emptySet()))
    }

    @Test
    fun `certificates are not read where nothing is checked`() {
        // Reading them unpacks a split archive, which is wasted where the answer is already known
        apkSignatureProblem(Build.VERSION_CODES.Q, declared) { fail("read on Android 10") }
        apkSignatureProblem(current, null) { fail("read without declared certificates") }
    }
}
