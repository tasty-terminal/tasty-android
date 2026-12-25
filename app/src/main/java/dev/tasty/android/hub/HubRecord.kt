package dev.tasty.android.hub

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.WorkerThread
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.DeviceRecord
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** A new recovery key whose user has not confirmed yet that they kept it. The key is not here. */
internal data class UnconfirmedKey(
    /** The SHA-256 of the key state the key belongs to, as 64 lower-case hex digits. */
    val fingerprint: String,
    /** The key epoch the change was made from; 0 when the account had no key state. */
    val beforeEpoch: Long,
    /**
     * The account revision the request expected. When the Hub is past it and the key epoch is still
     * [beforeEpoch], the change can no longer be applied.
     */
    val expectedRevision: Long,
)

/** What this device remembers about one account. */
internal data class HubAccountRecord(
    /** The mode and the generations seen last; null when no key state was ever seen. */
    val seen: DeviceRecord? = null,
    val newKeys: List<UnconfirmedKey> = emptyList(),
)

/**
 * What this device remembers about one Hub. Nothing in it is secret, but the device name and the
 * account ids are the user's, so [toString] leaves them out. It outlives a sign-out.
 */
internal data class HubRecord(
    /** The name the user gave this device: null for none yet, empty for "do not send one". */
    val deviceName: String? = null,
    /** By account id. */
    val accounts: Map<String, HubAccountRecord> = emptyMap(),
) {
    override fun toString(): String = "HubRecord(accounts=${accounts.size})"
}

/** What reading the record file gave. */
internal enum class HubRecordState {
    /** There is no file: the first use on this device. The record is empty. */
    New,

    /** The record is the one of the file. */
    Ready,

    /** The file could not be opened or read, which may pass. */
    Unreadable,

    /** A newer version of the app wrote the file. */
    Newer,

    /** The file is damaged. */
    Bad,
    ;

    /** Whether the app may use and write the record, and ask the Hub anything. */
    val usable: Boolean
        get() = this == New || this == Ready
}

/**
 * The file `record.json` of one Hub, next to the wrapped files of its [HubVault].
 *
 * The generations in it show that a Hub answers with an older state than this device has seen. So a
 * file that is there but cannot be read must never look like a first use, and only [read] decides
 * which it is: until it gave a state that is [HubRecordState.usable] nothing is written.
 */
internal class HubRecordFile(
    private val file: File,
    /** [HubVault.lock]. */
    private val lock: Any,
    private val readAll: (FileDescriptor) -> ByteArray = { FileInputStream(it).readBytes() },
) {
    // Guarded by the lock.
    private var state: HubRecordState? = null
    private var current = HubRecord()
    private var saved = true

    /**
     * Reads the file, unless an earlier call already gave a usable state: the record in memory may
     * then be newer than the file.
     */
    @WorkerThread
    fun read(): HubRecordState =
        synchronized(lock) {
            state?.takeIf { it.usable } ?: load().also { state = it }
        }

    /** The record. Only after a [read] with a usable state. */
    fun record(): HubRecord =
        synchronized(lock) {
            checkUsable()
            current
        }

    /**
     * Changes the record and writes it. False when the file could not be written: the change still
     * holds in memory, and the next call writes it again, also one that changes nothing.
     */
    @WorkerThread
    fun update(change: (HubRecord) -> HubRecord): Boolean =
        synchronized(lock) {
            checkUsable()
            val next = change(current)
            if (saved && next == current) return true
            current = next
            saved = attempt("written") { write(HubRecordJson.encode(next).toByteArray(Charsets.UTF_8)) }
            if (saved) state = HubRecordState.Ready
            saved
        }

    /**
     * Deletes a file that is [HubRecordState.Bad]; the device then starts like on the first use.
     * False when it is still there. Delete the wrapped files first ([HubVault.forget]).
     */
    @WorkerThread
    fun deleteDamaged(): Boolean =
        synchronized(lock) {
            check(state == HubRecordState.Bad) { "only a damaged record is deleted" }
            val gone =
                attempt("deleted") {
                    try {
                        Os.remove(file.path)
                    } catch (e: ErrnoException) {
                        if (e.errno != OsConstants.ENOENT) throw e
                    }
                }
            if (gone) state = HubRecordState.New
            gone
        }

    private fun checkUsable() = check(state?.usable == true) { "the record was not read" }

    private fun load(): HubRecordState {
        val content =
            try {
                open(file, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK) { fd ->
                    if (OsConstants.S_ISREG(Os.fstat(fd).st_mode)) readAll(fd) else null
                }
            } catch (e: OpenFailure) {
                // The only error that means there is no file. File.exists() is also false when a folder
                // above cannot be searched.
                if (e.errno == OsConstants.ENOENT) return HubRecordState.New
                Log.w(TAG, "the record could not be opened: errno ${e.errno}")
                return HubRecordState.Unreadable
            } catch (e: ErrnoException) {
                Log.w(TAG, "the record could not be read: errno ${e.errno}")
                return HubRecordState.Unreadable
            } catch (e: IOException) {
                Log.w(TAG, "the record could not be read: ${e.javaClass.simpleName}")
                return HubRecordState.Unreadable
            }
        if (content == null) {
            Log.w(TAG, "the record is not a regular file")
            return HubRecordState.Unreadable
        }
        return when (val decoded = HubRecordJson.decode(content)) {
            is HubRecordJson.Decoded.Record -> {
                current = decoded.record
                HubRecordState.Ready
            }

            HubRecordJson.Decoded.Newer -> {
                HubRecordState.Newer
            }

            HubRecordJson.Decoded.Bad -> {
                HubRecordState.Bad
            }
        }
    }

    /** Puts [content] in the place of the file in one step, and syncs everything on the way. */
    private fun write(content: ByteArray) {
        val folder = checkNotNull(file.parentFile)
        makeFolder(checkNotNull(folder.parentFile))
        makeFolder(folder)
        val temporary = File(folder, "${file.name}.tmp")
        val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_NOFOLLOW
        open(temporary, flags) { fd ->
            FileOutputStream(fd).write(content)
            Os.fsync(fd)
        }
        Os.rename(temporary.path, file.path)
        syncFolder(folder)
    }

    private fun makeFolder(folder: File) {
        try {
            Os.mkdir(folder.path, FOLDER_MODE)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EEXIST) throw e
        }
        // Also for a folder that was there: the call that made it may have failed before its sync.
        syncFolder(checkNotNull(folder.parentFile))
    }

    private fun syncFolder(folder: File) = open(folder, OsConstants.O_RDONLY) { Os.fsync(it) }

    /** Runs [block] with [path] open and closes it. */
    private inline fun <T> open(
        path: File,
        flags: Int,
        block: (FileDescriptor) -> T,
    ): T {
        val fd =
            try {
                Os.open(path.path, flags or OsConstants.O_CLOEXEC, FILE_MODE)
            } catch (e: ErrnoException) {
                throw OpenFailure(e)
            }
        try {
            return block(fd)
        } finally {
            Os.close(fd)
        }
    }

    private inline fun attempt(
        what: String,
        change: () -> Unit,
    ): Boolean =
        try {
            change()
            true
        } catch (e: ErrnoException) {
            Log.w(TAG, "the record could not be $what: errno ${e.errno}")
            false
        } catch (e: IOException) {
            Log.w(TAG, "the record could not be $what: ${e.javaClass.simpleName}")
            false
        }

    /** `open` itself failed, with [errno]. */
    private class OpenFailure(
        cause: ErrnoException,
    ) : IOException(cause) {
        val errno: Int = cause.errno
    }

    companion object {
        const val NAME = "record.json"

        private const val TAG = "HubRecord"
        private const val FOLDER_MODE = 0b111_000_000
        private const val FILE_MODE = 0b110_000_000

        /** The record of the Hub at [address], whose vault is [vault]; make one for the process. */
        fun forHub(
            context: Context,
            address: String,
            vault: HubVault,
        ): HubRecordFile = HubRecordFile(File(HubVault.folder(context, address), NAME), vault.lock)
    }
}

/** The JSON of a [HubRecord], version 1. */
internal object HubRecordJson {
    private const val VERSION = 1L

    /** The largest counter the Hub counts to (2^53 - 1). */
    private const val MAX_COUNTER = (1L shl 53) - 1
    private const val SLOTS = 3
    private const val ENCRYPTED = "encrypted"
    private const val PLAIN = "plain"
    private val FINGERPRINT = Regex("[0-9a-f]{64}")

    sealed interface Decoded {
        class Record(
            val record: HubRecord,
        ) : Decoded

        data object Newer : Decoded

        data object Bad : Decoded
    }

    fun encode(record: HubRecord): String {
        val accounts = JSONObject()
        for ((id, account) in record.accounts) accounts.put(id, encode(account))
        val root = JSONObject().put("version", VERSION).put("accounts", accounts)
        if (record.deviceName != null) root.put("device_name", record.deviceName)
        return root.toString()
    }

    private fun encode(account: HubAccountRecord): JSONObject {
        val newKeys = JSONArray()
        for (key in account.newKeys) {
            newKeys.put(
                JSONObject()
                    .put("fingerprint", key.fingerprint)
                    .put("before_epoch", key.beforeEpoch)
                    .put("expected_revision", key.expectedRevision),
            )
        }
        val json = JSONObject().put("new_keys", newKeys)
        val seen = account.seen ?: return json
        val generations = JSONArray()
        for (generation in seen.generations) generations.put(generation?.toLong() ?: JSONObject.NULL)
        val mode =
            when (seen.mode) {
                AccountMode.ENCRYPTED -> ENCRYPTED
                AccountMode.PLAIN -> PLAIN
            }
        return json.put(
            "seen",
            JSONObject()
                .put("mode", mode)
                .put("key_epoch", seen.keyEpoch.toLong())
                .put("generations", generations),
        )
    }

    /** Every value has to be right: a part that is left out could be a generation that was seen. */
    fun decode(content: ByteArray): Decoded =
        try {
            // A new decoder reports bytes that are not UTF-8, where String() would replace them.
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content))
            val tokens = JSONTokener(text.toString())
            val root = tokens.nextValue().cast<JSONObject>()
            if (tokens.nextClean() != END) throw JSONException("text after the record")
            val version = root.get("version").whole()
            when {
                version > VERSION -> Decoded.Newer
                version == VERSION -> Decoded.Record(record(root))
                else -> Decoded.Bad
            }
        } catch (_: JSONException) {
            Decoded.Bad
        } catch (_: CharacterCodingException) {
            Decoded.Bad
        }

    private fun record(root: JSONObject): HubRecord {
        val accounts = root.get("accounts").cast<JSONObject>()
        return HubRecord(
            deviceName = if (root.has("device_name")) root.get("device_name").cast<String>() else null,
            accounts =
                accounts.keys().asSequence().associateWith { id ->
                    if (!HubSecretLayout.isAccountId(id)) throw JSONException("not an account id")
                    account(accounts.get(id).cast<JSONObject>())
                },
        )
    }

    private fun account(json: JSONObject): HubAccountRecord {
        val newKeys = json.get("new_keys").cast<JSONArray>()
        return HubAccountRecord(
            seen = if (json.has("seen")) seen(json.get("seen").cast<JSONObject>()) else null,
            newKeys =
                List(newKeys.length()) { at ->
                    val key = newKeys.get(at).cast<JSONObject>()
                    val fingerprint = key.get("fingerprint").cast<String>()
                    if (!FINGERPRINT.matches(fingerprint)) throw JSONException("not a fingerprint")
                    UnconfirmedKey(
                        fingerprint = fingerprint,
                        beforeEpoch = key.get("before_epoch").whole(0..MAX_COUNTER),
                        expectedRevision = key.get("expected_revision").whole(0..MAX_COUNTER),
                    )
                },
        )
    }

    private fun seen(json: JSONObject): DeviceRecord {
        val generations = json.get("generations").cast<JSONArray>()
        if (generations.length() != SLOTS) throw JSONException("not $SLOTS generations")
        return DeviceRecord(
            mode =
                when (json.get("mode")) {
                    ENCRYPTED -> AccountMode.ENCRYPTED
                    PLAIN -> AccountMode.PLAIN
                    else -> throw JSONException("not a mode")
                },
            keyEpoch = json.get("key_epoch").whole(1..MAX_COUNTER).toULong(),
            generations =
                List(SLOTS) { at ->
                    if (generations.isNull(at)) null else generations.get(at).whole(0..MAX_COUNTER).toULong()
                },
        )
    }

    /** What [JSONTokener.nextClean] gives at the end of the text. */
    private const val END = '\u0000'

    /** The value as it is written, where `getString` and `getLong` would convert another type. */
    private inline fun <reified T> Any.cast(): T = this as? T ?: throw JSONException("not the right type")

    private fun Any.whole(range: LongRange = Long.MIN_VALUE..Long.MAX_VALUE): Long {
        val value = if (this is Int) toLong() else cast<Long>()
        if (value !in range) throw JSONException("out of range")
        return value
    }
}
