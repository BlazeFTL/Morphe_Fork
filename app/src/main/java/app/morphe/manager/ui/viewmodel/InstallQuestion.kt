/*
 * Copyright 2027 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.ui.viewmodel

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

/** A question an install waits on until a screen gets it answered. */
@Stable
class InstallQuestion<S : Any, T : Any> internal constructor() {
    /** What the question is about, null while it is not asked. */
    var subject by mutableStateOf<S?>(null)
        private set

    private var answer: CompletableDeferred<T?>? = null

    /** Asks about [subject] and returns the answer, null where the user backs out of it. */
    internal suspend fun ask(subject: S): T? {
        val answer = CompletableDeferred<T?>().also { this.answer = it }
        this.subject = subject
        return answer.await()
    }

    /** Takes the answer to what is asked, null for backing out of it. */
    fun answer(value: T?) {
        // Gone ahead of what the install asks next, which may well be this question again
        subject = null
        answer?.complete(value)
    }
}
