package dev.tasty.android.net

/**
 * What the live tests write to the log and to failure messages: kinds, counts and states, never a
 * value the run gave (the server's address, the user) or text the server sent (messages, paths).
 * A log line is the test's own label and fields, each a name and a value the run produced.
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

    /** The fields of [check], for its log line. */
    fun fields(check: Check): List<Pair<String, Any?>> =
        listOf(
            "addrGiven" to check.addrGiven,
            "thread" to check.thread,
            "looper" to check.looper,
            "userSet" to check.userSet,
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

    /** The line of [label] and [fields]: the label, then each field as name=value. */
    fun line(
        label: String,
        fields: List<Pair<String, Any?>>,
    ): String = (listOf(label) + fields.map { (name, value) -> "$name=$value" }).joinToString(" ")

    /**
     * The line of [label] and [fields], once it may be written; else a failure that names none
     * of the values. No field's value may carry the run's host or user ([run]) or what the test
     * got from the server ([sent]) as whole words. The label and the field names are the test's
     * own words and are not looked at for those, so a value named like one of them ("user",
     * "home", a letter) is no leak there; but no part of the line may hold a value the server
     * sent of [WHOLE_LINE] characters or more, such as a path.
     */
    fun clean(
        label: String,
        fields: List<Pair<String, Any?>>,
        run: List<String?>,
        sent: Collection<String> = emptyList(),
    ): String {
        val line = line(label, fields)
        val inFields = fields.any { (_, value) -> (run + sent).any { carries(value.toString(), it) } }
        val inLine = sent.any { it.length >= WHOLE_LINE && line.contains(it) }
        check(!inFields && !inLine) { "the log text carries a value of the run" }
        return line
    }

    /** The length from which a value the server sent is looked for in the whole line. */
    const val WHOLE_LINE = 8

    /** Whether [text] holds the words of [value] in a row; a value with no word is never found. */
    fun carries(
        text: String,
        value: String?,
    ): Boolean {
        val wanted = words(value ?: return false)
        if (wanted.isEmpty()) return false
        return words(text).windowed(wanted.size).any { it == wanted }
    }

    private fun words(text: String): List<String> = text.split(NOT_A_WORD).filter { it.isNotEmpty() }

    private val NOT_A_WORD = Regex("[^A-Za-z0-9]+")

    /** The fields of a listing of the server's home: its length and the count of entries, not the path. */
    fun listing(
        home: String,
        entries: Int,
    ): List<Pair<String, Any?>> = listOf("length" to home.length, "entries" to entries)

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
