package dev.tasty.android.net

/**
 * What the live tests write to the log and to failure messages: kinds, counts and states, never a
 * value the run gave (the server's address, the user) or text the server sent (messages, paths).
 */
internal object LiveText {
    /**
     * One call of the local network check as the library made it, without the host, the address
     * or the user: only whether they were given.
     */
    data class Check(
        val addrGiven: Boolean,
        val thread: String,
        val looper: Boolean,
        val userSet: Boolean,
    )

    /** The record of a check of [host] at [addr]; neither is kept. */
    @Suppress("UNUSED_PARAMETER")
    fun check(
        host: String,
        addr: String?,
        thread: String,
        looper: Boolean,
        userSet: Boolean,
    ): Check = Check(addr != null, thread, looper, userSet)

    /**
     * [text] as it is, once it carries none of [values] (the run's host and user, and what the
     * caller got from the server); else a failure that names none of them.
     */
    fun clean(
        text: String,
        values: List<String?>,
    ): String {
        check(values.none { !it.isNullOrEmpty() && text.contains(it) }) { "the log text carries a value of the run" }
        return text
    }

    /** A listing of the server's home: the home's length and the count of entries, not the path. */
    fun listing(
        home: String,
        entries: Int,
    ): String = "home length ${home.length}, $entries entries"

    /** The result's kind only; an [SftpResult.Ok] can hold a path the server sent. */
    fun kind(result: SftpResult<*>): String =
        when (result) {
            is SftpResult.Ok -> "Ok"
            is SftpResult.Failed -> "Failed ${result.failure.javaClass.simpleName}"
            is SftpResult.Closed -> "Closed ${result.reason}"
        }

    fun describe(result: OpenResult<*>): String =
        when (result) {
            is OpenResult.Opened -> "opened"
            is OpenResult.Stopped -> "stopped ${result.reason}"
            is OpenResult.Failed -> "failed ${describe(result.failure)}"
        }

    /** The failure's class names only: a library message can carry what the server sent. */
    fun describe(failure: OpenFailure): String =
        when (failure) {
            is OpenFailure.Ssh -> "Ssh ${failure.cause.javaClass.simpleName}"
            is OpenFailure.Sftp -> "Sftp ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Exec -> "Exec ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Setup -> "Setup ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Files -> "Files ${failure.failure.javaClass.simpleName}"
            is OpenFailure.Target -> "Target ${failure.failure.kind}"
            is OpenFailure.ProfileStore -> "ProfileStore ${failure.failure.javaClass.simpleName}"
            OpenFailure.ProfileMissing -> "ProfileMissing"
            OpenFailure.NoSignals -> "NoSignals"
        }
}
