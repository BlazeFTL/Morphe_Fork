/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 *
 * Original hard forked code:
 * https://github.com/Jman-Github/Universal-ReVanced-Manager/blob/597b3173a004f5a9aae54326046dd7fd4c5b7777/app/src/main/java/app/revanced/manager/domain/installer/InstallerManager.kt
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.manager.domain.installer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import app.morphe.manager.R
import app.morphe.manager.data.room.apps.installed.InstallType
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.apk.isSystemApp
import app.morphe.manager.domain.manager.AfterPatching
import app.morphe.manager.domain.manager.InstallerPreferenceTokens
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.domain.manager.RootPatchMode
import app.morphe.manager.util.AOSP_INSTALLER_LABEL
import app.morphe.manager.util.AOSP_INSTALLER_PACKAGE
import app.morphe.manager.util.AOSP_INSTALLER_PACKAGE_LEGACY
import app.morphe.manager.util.APK_MIMETYPE
import app.morphe.manager.util.PLAY_STORE_INSTALLER_PACKAGE
import app.morphe.manager.util.simpleMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "Morphe InstallerManager"

/** How long an app may take to leave the device once its uninstall is reported done. */
private val UNINSTALL_SETTLE_TIMEOUT = 10.seconds
private val UNINSTALL_SETTLE_POLL = 250.milliseconds

class InstallerManager(
    private val app: Application,
    private val prefs: PreferencesManager,
    private val pm: PM,
    private val rootInstaller: RootInstaller,
    private val sessionInstaller: SessionInstaller
) {
    private val packageManager: PackageManager = app.packageManager
    private val dummyUri: Uri = InstallerFileProvider.buildUri(app, "dummy.apk")
    private val defaultInstallerComponent: ComponentName? by lazy { resolveDefaultInstallerComponent() }
    private val entryOrder = compareBy<Entry>({ it.label.lowercase() }, { it.activityLabel?.lowercase() })
    private val defaultInstallerPackage: String? get() = defaultInstallerComponent?.packageName
    private val hiddenInstallerPackages: Set<String>
        get() = prefs.installerHiddenComponents.getBlocking()
            .mapNotNull(ComponentName::unflattenFromString)
            .map { it.packageName }
            .toSet()

    /**
     * The installers to pick from, [selected] among them even once the device no longer offers it,
     * so a choice made earlier never drops out of the list.
     */
    fun listEntries(selected: Token): List<Entry> {
        val hiddenPackages = hiddenInstallerPackages
        val entries = listOf(
            Token.Internal,
            Token.PlayStore,
            Token.Root,
            Token.RootPlayStore,
            Token.Shizuku,
            Token.ShizukuPlayStore
        ).mapTo(mutableListOf()) { entryFor(it) }

        entries += queryInstallerActivities()
            .asSequence()
            // Every activity, as in the system's own chooser: an app can open an APK in several, and
            // nothing tells which of them installs it
            .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
            .distinct()
            .filterNot { component ->
                isDefaultComponent(component) || component.packageName in hiddenPackages
            }
            .map { entryFor(Token.Component(it)) }
            .sortedWith(entryOrder)

        entries += readCustomInstallerTokens()
            .filterNot { token ->
                token.componentName.packageName in hiddenPackages || entries.any { it.token == token }
            }
            .map { entryFor(it) }
            .sortedWith(entryOrder)

        if (entries.none { it.token == selected }) entries += entryFor(selected)

        return entries
    }

    fun describeEntry(token: Token): Entry = entryFor(token)

    fun parseToken(value: String?): Token {
        val token = when (value) {
            InstallerPreferenceTokens.SYSTEM -> Token.Internal
            InstallerPreferenceTokens.PLAY_STORE -> Token.PlayStore
            InstallerPreferenceTokens.ROOT -> Token.Root
            InstallerPreferenceTokens.ROOT_PLAY_STORE -> Token.RootPlayStore
            InstallerPreferenceTokens.SHIZUKU -> Token.Shizuku
            InstallerPreferenceTokens.SHIZUKU_PLAY_STORE -> Token.ShizukuPlayStore
            InstallerPreferenceTokens.INTERNAL, null, "" -> Token.Internal
            else -> ComponentName.unflattenFromString(value)?.let { component ->
                if (isDefaultComponent(component)) Token.Internal else Token.Component(component)
            } ?: Token.Internal
        }
        Log.d(TAG, "parseToken($value) -> ${token.describe()}")
        return token
    }

    fun tokenToPreference(token: Token): String = when (token) {
        Token.Internal -> InstallerPreferenceTokens.INTERNAL
        Token.PlayStore -> InstallerPreferenceTokens.PLAY_STORE
        Token.Root -> InstallerPreferenceTokens.ROOT
        Token.RootPlayStore -> InstallerPreferenceTokens.ROOT_PLAY_STORE
        Token.Shizuku -> InstallerPreferenceTokens.SHIZUKU
        Token.ShizukuPlayStore -> InstallerPreferenceTokens.SHIZUKU_PLAY_STORE
        is Token.Component -> token.componentName.flattenToString()
    }

    fun getPreferredToken(): Token = parseToken(prefs.installerPrimary.getBlocking())

    private val preferredToken: Flow<Token> =
        prefs.installerPrimary.flow.map(::parseToken).distinctUntilChanged()

    /** The [preferredEntries] read last, for a page to open with while it reads them again. Null until then. */
    @Volatile
    var knownEntries: List<Entry>? = null
        private set

    /** [listEntries] of the preferred installer, kept current as [current] does. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val preferredEntries: Flow<List<Entry>> = preferredToken
        .flatMapLatest { token -> current { listEntries(token) } }
        .onEach { knownEntries = it }

    /** [describeEntry] of the preferred installer, kept current as [current] does. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val preferredEntry: Flow<Entry> = preferredToken.flatMapLatest { token -> current { describeEntry(token) } }

    /** [shizukuStatus], kept current as [current] does. */
    val shizukuStatusUpdates: Flow<SessionInstaller.ShizukuStatus> = current(::shizukuStatus)

    /**
     * What [read] returns, read again while collected whenever an app or Shizuku changes, so an
     * installer that came, went or changed its availability shows up on its own. Each read asks
     * PackageManager or Shizuku, so it stays off the main thread, and a burst of changes is read once.
     */
    private fun <T> current(read: () -> T): Flow<T> =
        merge(pm.packageChanges.map { }, sessionInstaller.shizukuChanges)
            .onStart { emit(Unit) }
            .conflate()
            .map { read() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** Whether apps are patched for root mount without asking first. */
    fun mountsByDefault(): Boolean =
        rootInstaller.isDeviceRooted() && prefs.rootPatchMode.getBlocking() == RootPatchMode.MOUNT

    /** Whether a rooted device asks before patching whether to patch for root mount. */
    suspend fun promptsBeforePatching(): Boolean =
        rootInstaller.isDeviceRooted() && prefs.rootPatchMode.get() == RootPatchMode.ASK

    /**
     * Whether an install started right after patching reaches the user on its own, either
     * silently or through a confirmation the installer knows how to put in front of them.
     *
     * @param mount Whether the build is mounted rather than installed, which root does without
     *   any installer, so the setting alone decides whether it starts on its own.
     */
    suspend fun autoInstallAllowed(targetPackageName: String, mount: Boolean): Boolean {
        if (prefs.afterPatching.get() != AfterPatching.INSTALL) return false
        if (mount) return true

        return when (val token = parseToken(prefs.installerPrimary.get())) {
            // A system session only updates an app silently in some cases
            Token.Internal -> sessionInstaller.canUpdateSilently(targetPackageName)
            else -> token.supportsAutoInstall
        }
    }

    suspend fun updatePreferredToken(token: Token) {
        Log.d(TAG, "updatePreferredToken -> ${token.describe()}")
        prefs.installerPrimary.update(tokenToPreference(token))
    }

    /**
     * Takes the app recorded as [installType] under [packageName] off the device, through the preferred
     * installer. A mount only loses its root module, which leaves the stock app.
     *
     * @throws UninstallCancelledException if the user dismissed the uninstall dialog.
     */
    suspend fun uninstallPackage(packageName: String, installType: InstallType?) {
        if (installType == InstallType.MOUNT) rootInstaller.uninstall(packageName)
        else uninstall(packageName, getPreferredToken())
    }

    /**
     * Uninstalls [packageName] through [token], and through the system dialog where it can't without one.
     *
     * @throws UninstallCancelledException if the user dismissed the dialog.
     */
    suspend fun uninstall(packageName: String, token: Token) {
        if (!uninstallSilently(packageName, token)) sessionInstaller.uninstall(packageName)
    }

    /**
     * Uninstalls [packageName] through [token] without asking. False where it can't, or where the app is
     * still there after that, whatever was reported.
     */
    suspend fun uninstallSilently(packageName: String, token: Token): Boolean = withContext(Dispatchers.IO) {
        if (!token.isSilent || !availabilityFor(token).available) return@withContext false

        val installedAt = pm.getApplicationInfo(packageName)?.sourceDir
        // Told by the path, as an app that came with the system goes back to the build it came with
        fun isGone() = pm.getApplicationInfo(packageName)?.sourceDir != installedAt

        val result = try {
            if (token.usesShizuku) {
                sessionInstaller.uninstallShizuku(packageName)
            } else {
                rootInstaller.uninstallPackage(packageName)
                UninstallResult.Success
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            UninstallResult.Failure(e.simpleMessage())
        }
        when (result) {
            UninstallResult.Success -> installedAt == null || withTimeoutOrNull(UNINSTALL_SETTLE_TIMEOUT) {
                while (!isGone()) delay(UNINSTALL_SETTLE_POLL)
                true
            } ?: false

            is UninstallResult.Failure -> {
                Log.w(TAG, "Silent uninstall of $packageName failed: ${result.message}")
                isGone()
            }
        }
    }

    /** Whether an install can go through [token] as things stand, which for root asks for access to it. */
    suspend fun availability(token: Token): Availability = withContext(Dispatchers.IO) { availabilityFor(token) }

    /** How [apk] is installed as [expectedPackage] through [token], which has to be available. */
    suspend fun planFor(token: Token, apk: File, expectedPackage: String): InstallPlan = when (token) {
        Token.Internal -> InstallPlan.Internal
        Token.PlayStore -> InstallPlan.PlayStore
        Token.Root -> InstallPlan.Root
        Token.RootPlayStore -> InstallPlan.RootPlayStore
        Token.Shizuku -> InstallPlan.Shizuku
        Token.ShizukuPlayStore -> InstallPlan.ShizukuPlayStore
        is Token.Component -> withContext(Dispatchers.IO) { handOver(token, apk, expectedPackage) }
    }

    /**
     * Hands [plan] to its installer app and waits for how the install ends.
     *
     * @throws InstallCancelledException if the user dismissed the installer.
     */
    suspend fun installExternal(plan: InstallPlan.External): InstallResult {
        val startedAt = System.currentTimeMillis()
        try {
            return sessionInstaller.installWithApp(
                install = plan.intent,
                packageName = plan.expectedPackage,
                installerLabel = plan.installerLabel,
                reading = { InstallerFileProvider.isBeingRead(plan.uri) },
                installed = { installedSince(plan.expectedPackage, startedAt) }
            )
        } finally {
            // Held until here, as the other app reads the APK for as long as it installs, and past it
            // while that app still has an install open that nobody waits for anymore
            if (!InstallerFileProvider.isBeingRead(plan.uri)) {
                runCatching { app.revokeUriPermission(plan.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
    }

    /** Whether [packageName] was installed or updated at [time] or later. */
    private suspend fun installedSince(packageName: String, time: Long): Boolean = withContext(Dispatchers.IO) {
        runCatching { packageManager.getPackageInfo(packageName, 0).lastUpdateTime >= time }.getOrDefault(false)
    }

    private fun readCustomInstallerTokens(): List<Token.Component> =
        prefs.installerCustomComponents.getBlocking()
            .mapNotNull { ComponentName.unflattenFromString(it) }
            .distinct()
            .map { Token.Component(it) }

    /** Makes [apk] readable for the installer app behind [token] and describes how to open it there. */
    private fun handOver(token: Token.Component, apk: File, expectedPackage: String): InstallPlan.External {
        val uri = InstallerFileProvider.getUriForFile(app, apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIMETYPE)
            @SuppressLint("WrongConstant")
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            clipData = ClipData.newRawUri("APK", uri)
            // Not asked for a result: an installer that goes on in the background would keep an
            // empty screen over Morphe until it has one
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, app.packageName)
            component = token.componentName
        }
        @SuppressLint("WrongConstant")
        app.grantUriPermission(
            token.componentName.packageName,
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        return InstallPlan.External(
            intent = intent,
            uri = uri,
            expectedPackage = expectedPackage,
            installerLabel = resolveLabels(token.componentName).first,
            token = token
        )
    }

    /** The app's name with the activity's own, which is null where it only repeats the app's. */
    private fun resolveLabels(componentName: ComponentName): Pair<String, String?> =
        runCatching {
            val activityInfo: ActivityInfo = packageManager.getActivityInfo(componentName, 0)
            val appLabel = activityInfo.applicationInfo.loadLabel(packageManager).toString()
            val activityLabel = activityInfo.loadLabel(packageManager).toString()
            appLabel to activityLabel.takeIf { it != appLabel }
        }.getOrDefault(componentName.packageName to null)

    /**
     * How [token] is offered. Availability is only what can be told without asking for root, since
     * entries are read again on every change while an installer choice is on screen.
     */
    private fun entryFor(token: Token): Entry {
        val [label, description] = when (token) {
            Token.Internal ->
                R.string.home_app_info_install_type_system_installer to R.string.installer_internal_description
            Token.PlayStore ->
                R.string.home_app_info_install_type_play_store to R.string.installer_play_store_description
            Token.Root -> R.string.home_app_info_install_type_root to R.string.installer_root_description
            Token.RootPlayStore ->
                R.string.home_app_info_install_type_root_play_store to R.string.installer_root_play_store_description
            Token.Shizuku -> R.string.home_app_info_install_type_shizuku to R.string.installer_shizuku_description
            Token.ShizukuPlayStore ->
                R.string.home_app_info_install_type_shizuku_play_store to R.string.installer_shizuku_play_store_description
            is Token.Component -> {
                val [appLabel, activityLabel] = resolveLabels(token.componentName)
                return Entry(
                    token = token,
                    label = appLabel,
                    activityLabel = activityLabel,
                    description = token.componentName.packageName,
                    availability = availabilityFor(token, checkRoot = false),
                    iconPackageName = token.componentName.packageName
                )
            }
        }
        return Entry(
            token = token,
            label = app.getString(label),
            description = app.getString(description),
            availability = availabilityFor(token, checkRoot = false),
            iconPackageName = when (token) {
                Token.PlayStore, Token.RootPlayStore -> PLAY_STORE_INSTALLER_PACKAGE
                Token.Shizuku, Token.ShizukuPlayStore -> sessionInstaller.shizukuPackageName()
                else -> null
            }
        )
    }

    private fun availabilityFor(token: Token, checkRoot: Boolean = true): Availability = when (token) {
        Token.Internal,
        Token.PlayStore -> Availability(true)
        Token.Root,
        Token.RootPlayStore -> if (checkRoot) {
            if (!rootInstaller.hasRootAccess()) {
                Availability(false, R.string.installer_status_requires_root)
            } else {
                Availability(true)
            }
        } else {
            if (!rootInstaller.isDeviceRooted()) {
                Availability(false, R.string.installer_status_requires_root)
            } else {
                Availability(true)
            }
        }
        Token.Shizuku,
        Token.ShizukuPlayStore -> {
            if (!sessionInstaller.isShizukuInstalled()) {
                Availability(false, R.string.installer_status_shizuku_not_installed)
            } else if (checkRoot) {
                // Full availability check
                sessionInstaller.shizukuAvailability()
            } else {
                // Just verify Shizuku is installed (for UI display)
                Availability(true)
            }
        }

        is Token.Component -> {
            if (isComponentAvailable(token.componentName)) Availability(true)
            else Availability(false, R.string.installer_status_app_unavailable)
        }
    }

    // Asked of PackageManager, as Intent.resolveActivity returns a set component without looking it up
    private fun isComponentAvailable(componentName: ComponentName): Boolean =
        packageManager.resolveActivity(openApkIntent().setComponent(componentName), 0) != null

    /** Opens an APK that does not exist, only to ask which activities would take one. */
    private fun openApkIntent() = Intent(Intent.ACTION_VIEW)
        .setDataAndType(dummyUri, APK_MIMETYPE)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** The activities opening an APK, of apps that may install one. Each app is asked about only once. */
    private fun queryInstallerActivities(): List<ResolveInfo> =
        packageManager.queryIntentActivities(openApkIntent(), PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.exported }
            .groupBy { it.activityInfo.packageName }
            .filterKeys(::mayInstallPackages)
            .values.flatten()

    private fun resolveDefaultInstallerComponent(): ComponentName? {
        val candidates = queryInstallerActivities()
            .filter { it.activityInfo.applicationInfo.isSystemApp }

        if (candidates.isEmpty()) return null

        val preferredPackages = listOf(
            AOSP_INSTALLER_PACKAGE,
            AOSP_INSTALLER_PACKAGE_LEGACY
        )

        val chosen = preferredPackages.firstNotNullOfOrNull { pkg ->
            candidates.firstOrNull { it.activityInfo.packageName == pkg }
        } ?: candidates.firstOrNull { info ->
            info.loadLabel(packageManager).toString()
                .equals(AOSP_INSTALLER_LABEL, ignoreCase = true)
        } ?: candidates.first()

        val activityInfo = chosen.activityInfo
        return ComponentName(activityInfo.packageName, activityInfo.name)
    }

    private fun isDefaultComponent(componentName: ComponentName): Boolean =
        defaultInstallerPackage == componentName.packageName

    private fun mayInstallPackages(packageName: String): Boolean {
        val requestedPermissions = runCatching {
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
        }.getOrNull() ?: return false

        return requestedPermissions.any {
            it == Manifest.permission.REQUEST_INSTALL_PACKAGES ||
                    it == Manifest.permission.INSTALL_PACKAGES
        }
    }

    /**
     * An installer as it is offered. Holds no drawable, so two reads that found the same compare
     * equal and reading them again recomposes nothing until something changes.
     *
     * @param activityLabel What tells the activity from the others its app may offer, null for one
     *   named as the app and for an installer that is no activity.
     * @param iconPackageName The app whose icon stands for the installer, null for a generic one.
     */
    data class Entry(
        val token: Token,
        val label: String,
        val description: String?,
        val availability: Availability,
        val iconPackageName: String?,
        val activityLabel: String? = null
    )

    data class Availability(
        val available: Boolean,
        @param:StringRes val reason: Int? = null
    )

    sealed class Token {
        /**
         * Whether an install through it can go ahead right after patching, which is what the
         * auto-install setting is offered for. The system installer needs Android 12+ to update
         * silently.
         */
        val supportsAutoInstall: Boolean
            get() = isSilent || this == Internal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

        /** The same installer with Google Play as the install source, null where it has none. */
        val playStoreVariant: Token?
            get() = when (this) {
                Internal -> PlayStore
                Root -> RootPlayStore
                Shizuku -> ShizukuPlayStore
                else -> null
            }

        /** The installer a Play Store variant goes through, the token itself for any other. */
        val withoutPlayStore: Token
            get() = when (this) {
                PlayStore -> Internal
                RootPlayStore -> Root
                ShizukuPlayStore -> Shizuku
                else -> this
            }

        val isPlayStoreVariant: Boolean
            get() = withoutPlayStore != this

        /** Whether it installs with root, with or without Google Play as the install source. */
        val usesRoot: Boolean
            get() = withoutPlayStore == Root

        /** Whether it installs through Shizuku or Sui, with or without Google Play as the install source. */
        val usesShizuku: Boolean
            get() = withoutPlayStore == Shizuku

        /** Whether it installs and uninstalls without the user confirming it in a system dialog. */
        val isSilent: Boolean
            get() = usesRoot || usesShizuku

        object Internal : Token()
        object PlayStore : Token()

        object Root : Token()
        object RootPlayStore : Token()
        object Shizuku : Token()
        object ShizukuPlayStore : Token()
        data class Component(val componentName: ComponentName) : Token()
    }

    sealed class InstallPlan {
        /** The installer this plan goes through. */
        abstract val token: Token

        /** How an app installed through this plan is recorded. */
        val installType: InstallType
            get() = when (this) {
                Internal -> InstallType.DEFAULT
                PlayStore -> InstallType.PLAY_STORE
                Root -> InstallType.ROOT
                RootPlayStore -> InstallType.ROOT_PLAY_STORE
                Shizuku -> InstallType.SHIZUKU
                ShizukuPlayStore -> InstallType.SHIZUKU_PLAY_STORE
                is External -> InstallType.CUSTOM
            }

        data object Internal : InstallPlan() {
            override val token get() = Token.Internal
        }
        data object PlayStore : InstallPlan() {
            override val token get() = Token.PlayStore
        }
        data object Root : InstallPlan() {
            override val token get() = Token.Root
        }
        data object RootPlayStore : InstallPlan() {
            override val token get() = Token.RootPlayStore
        }
        data object Shizuku : InstallPlan() {
            override val token get() = Token.Shizuku
        }
        data object ShizukuPlayStore : InstallPlan() {
            override val token get() = Token.ShizukuPlayStore
        }
        data class External(
            val intent: Intent,
            val uri: Uri,
            val expectedPackage: String,
            val installerLabel: String,
            override val token: Token.Component
        ) : InstallPlan()
    }

    fun openShizukuApp(): Boolean = sessionInstaller.launchShizukuApp()

    fun shizukuStatus(): SessionInstaller.ShizukuStatus = sessionInstaller.shizukuStatus()

    fun requestShizukuPermission(): Boolean = sessionInstaller.requestShizukuPermission()
}

private fun InstallerManager.Token.describe(): String = when (this) {
    InstallerManager.Token.Internal -> "Internal"
    InstallerManager.Token.PlayStore -> "PlayStore"
    InstallerManager.Token.Root -> "Root"
    InstallerManager.Token.RootPlayStore -> "RootPlayStore"
    InstallerManager.Token.Shizuku -> "Shizuku"
    InstallerManager.Token.ShizukuPlayStore -> "ShizukuPlayStore"
    is InstallerManager.Token.Component -> "Component(${componentName.flattenToString()})"
}
