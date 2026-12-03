package dev.tasty.android.net

/**
 * What the live tests write to the log and to failure messages: kinds, counts and states, never a
 * value the run gave (the server's address, the user) or text the server sent (messages, paths).
 *
 * A log line is made of parts that cannot hold such a value, so none is looked for in it: the
 * label is a [Label] and each field name a [Key], both fixed here, and each field value a [Value],
 * which no string makes. A host, a user or a home written into a label or a field does not
 * compile, however short it is; and a value of the run that is spelled like a word of the line
 * ("failed", "true", "1") is no leak and fails nothing.
 *
 * What is left: a [Value] shows the name of a thread ([Value.of]), and the names of threads are
 * set in the process by the library and the tests, not by the server or the run; a test that named
 * a thread after a value of the run would write it. Failure messages are strings, outside these
 * types: the tests build them from [describe] and [kind], which give class and enum names only.
 */
internal object LiveText {
    /** The label of a log line: the test's own words, fixed here. */
    enum class Label(
        val text: String,
    ) {
        RefusedByTheGate("refused by the gate"),
        LocalNetworkPermission("local network permission"),
        WithThePermission("with the permission"),
        Check("check"),
        BackgroundThenForeground("background closed the handle and the foreground told the owner"),
        Home("home"),
        Session("session"),
        EnsureTimes("ensure us, new or kept then kept"),
        SessionsAfterTheClose("session list after the close"),
        AppEntryGate("app entry gate"),
        Question("question round trip"),
        UserName("user name"),
        Blocked("a check that says yes without the permission"),
        KeyPassphrase("app key passphrase"),
    }

    /** The name of a field of a log line, fixed here as the labels are. */
    enum class Key(
        val text: String,
    ) {
        AddrGiven("addrGiven"),
        ThreadName("thread"),
        Looper("looper"),
        UserSet("userSet"),
        Result("result"),
        Required("required"),
        Granted("granted"),
        Length("length"),
        Entries("entries"),
        Id("id"),
        State("state"),
        Sftp("sftp"),
        First("first"),
        Second("second"),
        Closed("closed"),
        Sessions("list"),
        Requests("requests"),
        Cause("cause"),
        Kind("kind"),
        Answered("answered"),
    }

    /**
     * The value of a field, shown as numbers, truth values, enum names, class names and thread
     * names show; none is made of a string, so none carries a host, a user or a path.
     */
    class Value private constructor(
        private val text: String,
    ) {
        override fun toString(): String = text

        override fun equals(other: Any?): Boolean = other is Value && other.text == text

        override fun hashCode(): Int = text.hashCode()

        companion object {
            fun of(number: Int): Value = Value(number.toString())

            fun of(number: Long): Value = Value(number.toString())

            fun of(number: UInt): Value = Value(number.toString())

            fun of(number: ULong): Value = Value(number.toString())

            fun of(flag: Boolean): Value = Value(flag.toString())

            fun of(entry: Enum<*>?): Value = Value(entry?.name.toString())

            /** The thread's name, which the process set. */
            fun of(thread: Thread): Value = Value(thread.name)

            /** The class name of [thing] only, also for a string: "String". */
            fun kindOf(thing: Any?): Value = Value(thing?.javaClass?.simpleName.toString())

            fun of(result: OpenResult<*>): Value = Value(LiveText.describe(result))

            fun of(result: SftpResult<*>): Value = Value(LiveText.kind(result))

            /** [parts] after one another, with a space between. */
            fun row(vararg parts: Value): Value = Value(parts.joinToString(" "))

            /**
             * [items] in brackets, with a comma between. Only the values are shown, never the
             * list's own [toString], which a list of another class could make say anything.
             */
            fun list(items: List<Value>): Value = Value(items.joinToString(", ", "[", "]") { it.text })
        }
    }

    /**
     * One call of the local network check as the library made it, without the host, the address
     * or the user: only whether they were given.
     */
    data class Check(
        val addrGiven: Boolean,
        val thread: Value,
        val looper: Boolean,
        val userSet: Boolean,
    )

    /** The fields of [check], for its log line. */
    fun fields(check: Check): List<Pair<Key, Value>> =
        listOf(
            Key.AddrGiven to Value.of(check.addrGiven),
            Key.ThreadName to check.thread,
            Key.Looper to Value.of(check.looper),
            Key.UserSet to Value.of(check.userSet),
        )

    /** The record of a check of [host] at [addr] on [thread]; neither is kept. */
    @Suppress("UNUSED_PARAMETER")
    fun check(
        host: String,
        addr: String?,
        thread: Thread,
        looper: Boolean,
        userSet: Boolean,
    ): Check = Check(addr != null, Value.of(thread), looper, userSet)

    /** The line of [label] and [fields]: the label, then each field as name=value. */
    fun line(
        label: Label,
        fields: List<Pair<Key, Value>>,
    ): String = (listOf(label.text) + fields.map { (key, value) -> "${key.text}=$value" }).joinToString(" ")

    /** The fields of a listing of the server's home: its length and the count of entries, not the path. */
    fun listing(
        home: String,
        entries: Int,
    ): List<Pair<Key, Value>> = listOf(Key.Length to Value.of(home.length), Key.Entries to Value.of(entries))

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
