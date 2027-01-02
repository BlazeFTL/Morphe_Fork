/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import android.app.Application
import android.os.Build
import android.os.StatFs
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.morphe.manager.domain.apk.PM
import app.morphe.manager.domain.repository.PatchBundleRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Free storage below which patching is warned against before it starts. */
const val LOW_DISK_SPACE_THRESHOLD_BYTES = 1_000_000_000L

/**
 * Asks about what stands against patching right now, before anything of a run is set up. A run of one
 * app and a queue go through it alike.
 */
@Stable
class RunGuard(
    private val app: Application,
    private val pm: PM,
    private val patchBundleRepository: PatchBundleRepository
) {
    sealed interface Question {
        /** Whether to allow installing apps ahead of the run, as Android 11 ends the app once that is granted. */
        data object InstallPermission : Question

        /** Whether to patch with only [freeBytes] of storage left. */
        data class LowDiskSpace(val freeBytes: Long) : Question

        /** Whether to update the sources first, as an update is out for one of them. */
        data object OutdatedPatches : Question
    }

    private enum class Answer { GO_ON, UPDATE, STOP }

    /** What is asked now. It stays up until the run has moved on, so it is not answered twice meanwhile. */
    var question by mutableStateOf<Question?>(null)
        private set

    /** The app the [question] is about, null for a queue and for an app only its APK tells. */
    var packageName: String? = null
        private set

    /** The version waiting for each source, see [PatchBundleRepository.pendingUpdates]. */
    val pendingUpdates get() = patchBundleRepository.pendingUpdates

    private var answer: CompletableDeferred<Answer>? = null

    // One given up takes its question back before the next one asks anything
    private val turn = Mutex()

    /**
     * Has [start] set a run of [packageName] up, once the user has nothing against it.
     *
     * @return Whether it did.
     */
    suspend fun pass(packageName: String? = null, start: suspend () -> Unit): Boolean = turn.withLock {
        this.packageName = packageName
        try {
            isClear().also { if (it) start() }
        } finally {
            question = null
        }
    }

    private suspend fun isClear(): Boolean {
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R && !pm.canInstallPackages()) {
            ask(Question.InstallPermission)
            if (!pm.canInstallPackages()) return false
        }

        // Low disk space is the most common cause of cryptic "file not found" errors and corrupt
        // output APKs during patching
        val freeBytes = StatFs(app.filesDir.absolutePath).availableBytes
        if (freeBytes < LOW_DISK_SPACE_THRESHOLD_BYTES && ask(Question.LowDiskSpace(freeBytes)) == Answer.STOP) {
            return false
        }

        if (pendingUpdates.value.isEmpty()) return true
        return when (ask(Question.OutdatedPatches)) {
            Answer.GO_ON -> true
            Answer.STOP -> false
            Answer.UPDATE -> {
                // It can take a while with nothing to show for it, so the question does not wait on it
                question = null
                // Asked for by the user, so it does not follow the auto updates setting
                patchBundleRepository.updateCheckAndAwait(allowUnsafeNetwork = true)
                true
            }
        }
    }

    private suspend fun ask(asked: Question): Answer {
        val given = CompletableDeferred<Answer>()
        answer = given
        question = asked
        return given.await()
    }

    /** Goes on despite what the [question] says. */
    fun goOn() = give(Answer.GO_ON)

    /** Updates the sources and goes on with the new patches. */
    fun updateFirst() = give(Answer.UPDATE)

    /** Gives the run up. */
    fun stop() = give(Answer.STOP)

    private fun give(given: Answer) {
        answer?.complete(given)
    }
}
