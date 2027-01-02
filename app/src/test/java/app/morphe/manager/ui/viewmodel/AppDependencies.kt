/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
import app.morphe.manager.data.room.AppDatabase
import app.morphe.manager.di.databaseModule
import app.morphe.manager.di.httpModule
import app.morphe.manager.di.managerModule
import app.morphe.manager.di.preferencesModule
import app.morphe.manager.di.repositoryModule
import app.morphe.manager.di.serviceModule
import app.morphe.manager.di.viewModelModule
import app.morphe.manager.di.workerModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowStatFs
import kotlin.time.Duration
import kotlin.time.TimeSource

/** The dependencies [app] runs on, over a database kept in memory and with [replaced] in place of its own. */
internal fun appDependencies(app: Application, replaced: Module = module { }): Koin = koinApplication {
    allowOverride(true)
    androidContext(app)
    modules(
        httpModule, preferencesModule, repositoryModule, serviceModule, managerModule, workerModule,
        viewModelModule, databaseModule,
        module { single { Room.inMemoryDatabaseBuilder(get<Context>(), AppDatabase::class.java).build() } },
        replaced
    )
}.koin

/** Has the device ready to patch on, with nothing for a run to ask about ahead of its APK. */
internal fun makeReadyToPatch(app: Application) {
    // Names the architecture the patcher runs on, which the test environment leaves out
    app.applicationInfo.nativeLibraryDir = "/data/app/lib/arm64"
    ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
    ShadowStatFs.registerStats(app.filesDir, 1_000_000, 1_000_000, 1_000_000)
    // One for the whole process, which outlives each of the tests
    if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
}

/** Runs the main thread for [timeout], or until [done]. */
internal fun runMain(timeout: Duration, done: () -> Boolean) {
    val start = TimeSource.Monotonic.markNow()
    while (!done() && start.elapsedNow() < timeout) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(10)
    }
}
