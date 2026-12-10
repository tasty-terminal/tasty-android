package dev.tasty.android.net

import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.AliasDestinationProblem
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.core.makeEd25519Key
import dev.tasty.android.core.wrappedKeyDelete
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.PortDiscoveryInput
import uniffi.tasty_net.PortModeKind
import uniffi.tasty_net.SshKey
import uniffi.tasty_net.SshTargetFailure
import uniffi.tasty_net.SshTargetRecord
import uniffi.tasty_net.TastyNet
import java.io.File
import java.lang.reflect.Modifier
import java.security.KeyStore
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException

/**
 * Registers SSH profiles with the library through [SshTargets] on a device: the target values,
 * the keys in memory, the reuse and the invalidation. Each test uses its own folders and Keystore
 * alias and removes only them.
 */
@RunWith(AndroidJUnit4::class)
class SshTargetsTest {
    private lateinit var parent: File
    private lateinit var alias: String
    private lateinit var entry: NetworkEntry
    private lateinit var vault: KeyVault
    private lateinit var keys: SshKeys
    private lateinit var profiles: SshProfiles
    private lateinit var maker: CountingMaker
    private lateinit var targets: SshTargets

    /** Makes keys with the library and records each call, each handle made and each closed. */
    private class CountingMaker : SshTargets.KeyMaker {
        var calls = 0

        /** Runs after each handle is made. */
        var afterMake: () -> Unit = {}
        val made = mutableListOf<SshKey>()
        val closed = mutableListOf<SshKey>()

        override fun make(text: String): SshKey {
            calls++
            return SshTargets.KeyMaker.LIBRARY
                .make(text)
                .also { made += it }
                .also { afterMake() }
        }

        override fun makeEncrypted(
            text: String,
            passphrase: String,
        ): SshKey {
            calls++
            return SshTargets.KeyMaker.LIBRARY
                .makeEncrypted(text, passphrase)
                .also { made += it }
                .also { afterMake() }
        }

        override fun close(key: SshKey) {
            closed += key
            key.close()
        }

        /** Every handle made was closed exactly once. */
        fun checkClosed() {
            val made = IdentityHashMap<SshKey, Int>().apply { made.forEach { put(it, 0) } }
            for (key in closed) made[key] = (made[key] ?: error("closed a handle not made here")) + 1
            assertTrue("closes: ${made.values}", made.values.all { it == 1 })
        }
    }

    @Before
    fun makeFolders() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-sshtargets-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        alias = "tasty-key-vault-test-${System.nanoTime()}"
        check(alias != KeyVault.APP_ALIAS)
        entry = NetworkEntry.open(File(parent, DeviceIdentity.KEY_DIR_NAME))
        vault = KeyVault(File(parent, KeyVault.DIR_NAME), alias)
        profiles = SshProfiles(File(parent, SshProfiles.DIR_NAME))
        keys = SshKeys(vault, entry.sshFolder, profiles)
        maker = CountingMaker()
        targets = SshTargets(entry.net, vault, profiles, maker)
    }

    @After
    fun removeFoldersAndAlias() {
        targets.close()
        entry.close()
        parent.deleteRecursively()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    /** The OpenSSH fingerprint of a public key line: SHA-256 of the key blob, unpadded base64. */
    private fun fingerprintOf(line: String): String {
        val blob = Base64.decode(line.split(' ')[1], Base64.DEFAULT)
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.encodeToString(digest, Base64.NO_PADDING or Base64.NO_WRAP)
    }

    /**
     * The profiles' targets by alias. It checks that each target whose discovery names no remote
     * file has its bare-port target, and that no other bare-port target is left.
     */
    private fun registered(): Map<String, SshTargetRecord> {
        val (portOnly, own) = entry.net.sshTargets().partition { SshTargets.isPortOnlyAlias(it.alias) }
        val expected =
            own.filter { it.discovery?.explicitPortFile == null }.map { SshTargets.portOnlyAliasOf(it.alias) }.toSet()
        assertEquals(expected, portOnly.map { it.alias }.toSet())
        return own.associateBy { it.alias }
    }

    private fun portOnlyTarget(alias: String) =
        entry.net.sshTargets().single { it.alias == SshTargets.portOnlyAliasOf(alias) }

    private fun registeredKeys(alias: String) = registered().getValue(alias).keys.map { it.fingerprint }

    private fun failure(block: () -> Unit) = assertThrows(SshTargetException::class.java, block)

    @Test
    fun aProfileIsRegisteredUnderItsAliasWithTheDefaultsAndItsKey() {
        val line = keys.make("k", "phone key").publicLine!!
        val profile = profiles.add("box", listOf("k"))
        val fingerprints = targets.ensure(profile).fingerprints
        Log.i(TAG, "registered: $fingerprints")
        assertEquals(listOf(fingerprintOf(line)), fingerprints.map { it.fingerprint })
        assertEquals("ssh-ed25519", fingerprints.single().keyType)

        val record = registered().getValue("box")
        assertEquals("box", record.destination)
        assertNull(record.port)
        assertNull(record.identityFile)
        assertEquals(emptyList<String>(), record.options)
        assertEquals(
            PortDiscoveryInput(
                PortModeKind.AUTO,
                "tasty",
                listOf("port", "--record"),
                ".tasty",
                "tasty.port.record-v2",
                null,
            ),
            record.discovery,
        )
        assertEquals(listOf(fingerprintOf(line)), record.keys.map { it.fingerprint })
        assertEquals(1, maker.made.size)
        maker.checkClosed()

        // Reused while nothing changed.
        assertEquals(emptyList<Any>(), targets.ensure(profile).fingerprints)
        assertEquals(1, maker.made.size)
        assertEquals(listOf("box"), registered().keys.toList())
    }

    @Test
    fun aBarePortTargetGoesWithTheRecordTargetUnlessTheProfileNamesItsFile() {
        val line = keys.make("k", "phone key").publicLine!!
        val profile = profiles.add("box", listOf("k"), TastyDiscovery(null, null, ".tasty-debug", null, null))
        val made = targets.ensure(profile)
        assertEquals(SshTargets.portOnlyAliasOf("box"), made.portOnlyAlias)
        val portOnly = portOnlyTarget("box")
        assertEquals("box", portOnly.destination)
        assertEquals(
            PortDiscoveryInput(PortModeKind.AUTO, "tasty", listOf("port"), ".tasty-debug", "tasty.port", null),
            portOnly.discovery,
        )
        assertEquals(listOf(fingerprintOf(line)), portOnly.keys.map { it.fingerprint })
        // Reused together.
        assertEquals(made.portOnlyAlias, targets.ensure(profile).portOnlyAlias)
        assertEquals(1, maker.made.size)

        // Made again when the library lost only the bare-port target.
        check(entry.net.removeSshTarget(SshTargets.portOnlyAliasOf("box")))
        assertEquals(1, targets.ensure(profile).fingerprints.size)
        assertEquals(setOf("box"), registered().keys)

        // A profile that names its file has none, and its old one goes.
        profile.discovery.explicitPortFile = "/run/tasty.port.record-v2"
        check(profiles.update(profile) == ProfileSave.Published)
        assertNull(targets.ensure(profile).portOnlyAlias)
        assertEquals(setOf("box"), registered().keys)

        // Removed together.
        assertTrue(targets.forget(profile.id))
        profile.discovery.explicitPortFile = null
        check(profiles.update(profile) == ProfileSave.Published)
        targets.ensure(profile)
        assertTrue(targets.forget(profile.id))
        assertEquals(emptyList<SshTargetRecord>(), entry.net.sshTargets())
        maker.checkClosed()
    }

    @Test
    fun theProfilesDiscoveryValuesAreKeptAndTheMissingOnesFilled() {
        val discovery = TastyDiscovery("/opt/tasty/bin/tasty", listOf("port", ""), null, "p.port", null)
        val profile = profiles.add("box", emptyList(), discovery)
        targets.ensure(profile)
        assertEquals(
            PortDiscoveryInput(PortModeKind.AUTO, "/opt/tasty/bin/tasty", listOf("port", ""), ".tasty", "p.port", null),
            registered().getValue("box").discovery,
        )
        assertEquals(emptyList<String>(), registered().getValue("box").keys)
    }

    @Test
    fun aProfileChangedInPlaceAndStoredIsRegisteredAgain() {
        val a = keys.make("a", "a").publicLine!!
        val b = keys.make("b", "b").publicLine!!
        val names = mutableListOf("a", "b")
        val profile = profiles.add("box", names, TastyDiscovery(null, null, null, null, null))
        targets.ensure(profile)

        profile.discovery.portFile = "other.port"
        check(profiles.update(profile) == ProfileSave.Published)
        assertEquals(2, targets.ensure(profile).fingerprints.size)
        assertEquals("other.port", registered().getValue("box").discovery?.portFile)

        names.reverse()
        check(profiles.update(profile) == ProfileSave.Published)
        assertEquals(2, targets.ensure(profile).fingerprints.size)
        assertEquals(listOf(fingerprintOf(b), fingerprintOf(a)), registeredKeys("box"))
        maker.checkClosed()
    }

    @Test
    fun keyNamesChangedInPlaceWhileTheKeysAreMadeDoNotMixInAnotherKey() {
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val k = keys.make("k", "k").publicLine!!
        keys.make("k2", "k2")
        val names = mutableListOf("locked", "k")
        val profile = profiles.add("box", names)
        // The caller's list names k2 while the keys are made and k again once the second handle is
        // made, before the keys are compared.
        maker.afterMake = { if (maker.made.size == 2) names[1] = "k" }
        targets.ensure(profile) {
            names[1] = "k2"
            "test passphrase".toCharArray()
        }
        assertEquals(
            listOf(fingerprintOf(SshKeyFixtures.OPENSSH_LOCKED_PUB), fingerprintOf(k)),
            registeredKeys("box"),
        )
        maker.checkClosed()
    }

    @Test
    fun keyNamesChangedBetweenTheNameAndCountReadsDoNotRegisterADeletedKey() {
        keys.make("a", "a")
        keys.make("b", "b")
        check(vault.delete("b").removed)
        // Deleting a after its handle is made gives it the count b has now.
        assertEquals(1L, vault.generation("a"))
        assertEquals(2L, vault.generation("b"))
        val stored = profiles.add("box", listOf("a"))
        // The caller's list names a when it is first read and b on every later read.
        var reads = 0
        val names =
            object : AbstractList<String>() {
                override val size = 1

                override fun get(index: Int) = if (reads++ == 0) "a" else "b"
            }
        maker.afterMake = { check(vault.delete("a").removed) }
        val failure = failure { targets.ensure(stored.copy(keyNames = names)) }
        assertEquals(SshTargetException.Kind.KeyMissing, failure.kind)
        assertEquals("a", failure.subject)
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(1, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun anAliasChangedWhileTheKeyNamesAreReadIsNotRegistered() {
        keys.make("k", "k")
        val stored = profiles.add("me@box", listOf("k"))
        // The caller's copy reads box when its alias is checked and me@box, the stored alias,
        // from the first read of its key names on.
        lateinit var caller: SshProfile
        val names =
            object : AbstractList<String>() {
                override val size = 1

                override fun get(index: Int): String {
                    caller.alias = "me@box"
                    return "k"
                }
            }
        caller = stored.copy(alias = "box", keyNames = names)
        val refused = failure { targets.ensure(caller) }
        assertEquals(SshTargetException.Kind.AliasNotDestination, refused.kind)
        assertEquals("me@box", refused.subject)
        assertEquals(emptyMap<String, Any>(), registered())
        maker.checkClosed()
    }

    @Test
    fun aLockedKeyKeepsTheOldRegistrationUntilItsPassphraseOpensIt() {
        val plain = keys.make("k", "plain").publicLine!!
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val first = profiles.add("box", listOf("k"))
        targets.ensure(first)
        val second = first.copy(keyNames = listOf("locked"))
        check(profiles.update(second) == ProfileSave.Published)

        val noAnswer = failure { targets.ensure(second) }
        assertEquals(SshTargetException.Kind.PassphraseRequired, noAnswer.kind)
        assertEquals("locked", noAnswer.subject)
        assertEquals(listOf(fingerprintOf(plain)), registeredKeys("box"))

        val wrong = "not it".toCharArray()
        val wrongFailure = failure { targets.ensure(second) { wrong } }
        assertEquals(SshTargetException.Kind.WrongPassphrase, wrongFailure.kind)
        assertTrue(wrong.all { it == '\u0000' })
        assertEquals(listOf(fingerprintOf(plain)), registeredKeys("box"))

        val right = "test passphrase".toCharArray()
        val asked = mutableListOf<String>()
        val fingerprints =
            targets
                .ensure(second) {
                    asked += it
                    right
                }.fingerprints
        assertEquals(listOf("locked"), asked)
        assertTrue(right.all { it == '\u0000' })
        assertEquals(listOf(fingerprintOf(SshKeyFixtures.OPENSSH_LOCKED_PUB)), fingerprints.map { it.fingerprint })
        assertEquals(fingerprints.map { it.fingerprint }, registeredKeys("box"))
        maker.checkClosed()
    }

    @Test
    fun aMissingKeyOrStoredBytesThatAreNotTextAreRefused() {
        val missing = profiles.add("missing", listOf("none"))
        val gone = failure { targets.ensure(missing) }
        assertEquals(SshTargetException.Kind.KeyMissing, gone.kind)
        assertEquals("none", gone.subject)

        check(vault.store("bad", byteArrayOf(-1, -2, 'a'.code.toByte())) == KeyVault.StoreResult.Inserted)
        val bad = profiles.add("bad", listOf("bad"))
        val notText = failure { targets.ensure(bad) }
        assertEquals(SshTargetException.Kind.KeyUnreadable, notText.kind)
        // Refused by the UTF-8 check before the library is asked to read it.
        assertNull(notText.cause)
        assertEquals(0, maker.calls)

        check(vault.store("text", "not a key".toByteArray()) == KeyVault.StoreResult.Inserted)
        val text = profiles.add("text", listOf("text"))
        val unreadable = failure { targets.ensure(text) }
        Log.i(TAG, "not a key: ${unreadable.kind} ${unreadable.cause}")
        assertEquals(SshTargetException.Kind.KeyUnreadable, unreadable.kind)
        // The same kind for text the library refused, with its failure as the cause.
        assertEquals(1, maker.calls)
        assertTrue(unreadable.cause != null)

        assertEquals(emptyMap<String, Any>(), registered())
        maker.checkClosed()
    }

    @Test
    fun aProfileWithSeveralKeysClosesEveryHandleAlsoWhenALaterKeyFails() {
        keys.make("a", "a")
        keys.make("b", "b")
        val profile = profiles.add("box", listOf("a", "b", "none"))
        assertEquals(SshTargetException.Kind.KeyMissing, failure { targets.ensure(profile) }.kind)
        assertEquals(2, maker.made.size)
        maker.checkClosed()

        val two = profile.copy(keyNames = listOf("a", "b"))
        check(profiles.update(two) == ProfileSave.Published)
        assertEquals(2, targets.ensure(two).fingerprints.size)
        assertEquals(4, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun aCancelInALaterKeysQuestionClosesTheHandlesMadeBefore() {
        keys.make("k", "plain")
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("k", "locked"))
        assertThrows(CancellationException::class.java) {
            targets.ensure(profile) { throw CancellationException("open cancelled") }
        }
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(1, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun aLibraryThatRefusesTheTargetLeavesEveryHandleClosed() {
        keys.make("a", "a")
        keys.make("b", "b")
        val profile = profiles.add("box", listOf("a", "b"))
        // The library without an SSH setup refuses every target, after the keys are made.
        TastyNet(NetworkEntry.config(File(parent, "plain-net")), null).use { plain ->
            val refusing = SshTargets(plain, vault, profiles, maker)
            try {
                val refused = failure { refusing.ensure(profile) }
                Log.i(TAG, "refused: ${refused.cause}")
                assertEquals(SshTargetException.Kind.Refused, refused.kind)
                assertTrue(refused.cause is SshTargetFailure.NoSshSetup)
            } finally {
                refusing.close()
            }
        }
        assertEquals(2, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun aChangedKeyDropsTheRegistrationsThatUseIt() {
        val old = keys.make("k", "old").publicLine!!
        val profile = profiles.add("box", listOf("k"))
        val other = profiles.add("other")
        targets.ensure(profile)
        targets.ensure(other)

        // The same name stored again keeps the key and the registration.
        assertEquals(KeyVault.StoreResult.Exists, keys.make("k", "again").stored)
        assertEquals(listOf(fingerprintOf(old)), registeredKeys("box"))
        assertEquals(emptyList<Any>(), targets.ensure(profile).fingerprints)

        check(vault.delete("k").removed)
        assertEquals(listOf("other"), registered().keys.toList())
        assertEquals(SshTargetException.Kind.KeyMissing, failure { targets.ensure(profile) }.kind)

        // The profile still names the key, so only the vault takes a new one under the name.
        assertThrows(KeyNameInUseException::class.java) { keys.make("k", "new") }
        val made = makeEd25519Key("new")
        check(vault.store("k", made.privateOpenssh) == KeyVault.StoreResult.Inserted)
        val new = made.publicLine
        assertNotEquals(old, new)
        assertEquals(listOf(fingerprintOf(new)), targets.ensure(profile).fingerprints.map { it.fingerprint })
        assertEquals(listOf(fingerprintOf(new)), registeredKeys("box"))
        maker.checkClosed()
    }

    @Test
    fun aDeleteWhoseSyncFailsStillDropsTheRegistration() {
        keys.make("k", "k")
        val profile = profiles.add("box", listOf("k"))
        targets.ensure(profile)
        assertEquals(listOf("box"), registered().keys.toList())
        // A vault over the same folder whose real delete is reported as the folder sync failing after it.
        val failing =
            KeyVault(File(parent, KeyVault.DIR_NAME), alias) { dir, name ->
                wrappedKeyDelete(dir, name)
                FileChange.PublishedUnsynced("sync failed for the test")
            }
        assertTrue(failing.delete("k") is KeyVault.Removal.RemovedUnsynced)
        assertEquals(emptyList<String>(), registered().keys.toList())
        assertEquals(SshTargetException.Kind.KeyMissing, failure { targets.ensure(profile) }.kind)
        maker.checkClosed()
    }

    @Test
    fun closingRemovesTheRegistrationsAndAShutDownLibraryGetsThemAgain() {
        keys.make("k", "c")
        val profile = profiles.add("box", listOf("k"))
        val other = profiles.add("other")
        assertEquals(1, targets.ensure(profile).fingerprints.size)
        targets.ensure(other)

        entry.net.shutdown()
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(1, targets.ensure(profile).fingerprints.size)
        assertEquals(listOf("box"), registered().keys.toList())

        targets.ensure(other)
        targets.close()
        assertEquals(emptyMap<String, Any>(), registered())
        maker.checkClosed()
    }

    @Test
    fun forgettingATargetTheLibraryNoLongerHasIsFalse() {
        val profile = profiles.add("box")
        targets.ensure(profile)
        entry.net.shutdown()
        assertTrue(!targets.forget(profile.id))
        // Registered again, it is forgotten with true.
        targets.ensure(profile)
        assertTrue(targets.forget(profile.id))
        assertEquals(emptyMap<String, Any>(), registered())
    }

    @Test
    fun anEnsureThatRunsWhileTheObjectClosesRegistersNothing() {
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("locked"))
        val closing =
            failure {
                targets.ensure(profile) {
                    targets.close()
                    "test passphrase".toCharArray()
                }
            }
        assertEquals(SshTargetException.Kind.Closed, closing.kind)
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(1, maker.made.size)
        maker.checkClosed()

        assertEquals(SshTargetException.Kind.Closed, failure { targets.ensure(profile) }.kind)
        assertEquals(emptyMap<String, Any>(), registered())
        // Closed comes first, also for an alias that is refused on its own.
        val wrong = profiles.add("me@box")
        assertEquals(SshTargetException.Kind.Closed, failure { targets.ensure(wrong) }.kind)
    }

    @Test
    fun closingAfterTheLibraryObjectIsClosedStillClearsTheTargetsObject() {
        keys.make("k", "c")
        val profile = profiles.add("box", listOf("k"))
        targets.ensure(profile)
        val listeners = vault.changeListenerCount
        assertTrue(listeners >= 1)
        entry.close()
        targets.close()
        val field = SshTargets::class.java.getDeclaredField("registered").apply { isAccessible = true }
        assertEquals(emptyMap<String, Any>(), field.get(targets))
        assertEquals(SshTargetException.Kind.Closed, failure { targets.ensure(profile) }.kind)
        // Its listener is removed from the key store too.
        assertEquals(listeners - 1, vault.changeListenerCount)
        maker.checkClosed()
    }

    @Test
    fun aKeyStoredWhenItsPublicKeyFileCannotBeWrittenStillDropsTheRegistration() {
        val old = keys.make("k", "old").publicLine!!
        val profile = profiles.add("box", listOf("k"))
        targets.ensure(profile)
        // The key file goes behind the vault's back, so the registration stays until the next store.
        check(File(File(parent, KeyVault.DIR_NAME), "k.wrapped").delete())
        assertEquals(listOf(fingerprintOf(old)), registeredKeys("box"))

        // A folder where the public key file goes makes its write fail after the key is stored.
        check(entry.sshFolder.publicKeyFile("k").delete())
        check(entry.sshFolder.publicKeyFile("k").mkdirs())
        // A name takes a new key only while no profile names it; the registration made before stays.
        check(profiles.dropKeyName("k") == ProfileSave.Published)
        val before = vault.generation("k")
        // The key is stored all the same; the failed write comes back with it.
        val made = keys.make("k", "new")
        Log.i(TAG, "public key file: ${made.publicFailure}")
        assertTrue(made.publicFailure is SshFileException)
        assertEquals(before + 1, vault.generation("k"))
        // The store dropped the registration of the old key, though the public key file was not written.
        assertEquals(emptyMap<String, Any>(), registered())
        check(profiles.update(profile) == ProfileSave.Published)
        val fingerprints = targets.ensure(profile).fingerprints
        assertEquals(1, fingerprints.size)
        assertEquals(fingerprints.map { it.fingerprint }, registeredKeys("box"))
        maker.checkClosed()
    }

    @Test
    fun aKeyDeletedWhileThePassphraseIsAskedIsNotRegistered() {
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("locked"))
        val failure =
            failure {
                targets.ensure(profile) {
                    check(vault.delete("locked").removed)
                    "test passphrase".toCharArray()
                }
            }
        assertEquals(SshTargetException.Kind.KeyMissing, failure.kind)
        assertEquals(emptyMap<String, Any>(), registered())
        // The key is read again after the passphrase, finds nothing and makes no handle.
        assertEquals(0, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun aKeyDeletedAfterItsHandleIsMadeIsNotRegistered() {
        keys.make("k", "plain")
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("k", "locked"))
        val failure =
            failure {
                targets.ensure(profile) {
                    // The handle of k is made already; the counts compared before registering see it.
                    check(vault.delete("k").removed)
                    "test passphrase".toCharArray()
                }
            }
        assertEquals(SshTargetException.Kind.KeyMissing, failure.kind)
        assertEquals("k", failure.subject)
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(2, maker.made.size)
        maker.checkClosed()
    }

    @Test
    fun aProfileChangedWhileThePassphraseIsAskedIsRegisteredAsStored() {
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("locked"))
        var renamed: SshProfile? = null
        val made =
            targets.ensure(profile) {
                if (renamed == null) renamed = profiles.renamed(profile.id, "box-2")
                "test passphrase".toCharArray()
            }
        assertEquals(1, made.fingerprints.size)
        // The registration returned is the one made, under the stored alias.
        assertEquals("box-2", made.alias)
        assertTrue(made.stamp === targets.currentStamp(profile.id))
        assertEquals(listOf("box-2"), registered().keys.toList())
        assertEquals(2, maker.made.size)
        maker.checkClosed()

        // A removed profile is forgotten first; registering it again finds it gone.
        check(profiles.remove(profile.id) == ProfileSave.Published)
        assertTrue(targets.forget(profile.id))
        val removed = failure { targets.ensure(renamed!!) { "test passphrase".toCharArray() } }
        assertEquals(SshTargetException.Kind.Changed, removed.kind)
        maker.checkClosed()
    }

    @Test
    fun theFingerprintsKeepTheirMeaning() {
        val line = keys.make("k", "phone key").publicLine!!
        val profile = profiles.add("box", listOf("k"))
        assertNull(targets.currentStamp(profile.id))

        // A new registration: the fingerprints of the keys it registered, and a new stamp.
        val first = targets.ensure(profile)
        assertEquals("box", first.alias)
        assertEquals(listOf(fingerprintOf(line)), first.fingerprints.map { it.fingerprint })
        assertTrue(first.stamp === targets.currentStamp(profile.id))

        // A reuse: no fingerprints, the same stamp.
        val again = targets.ensure(profiles.get(profile.id)!!)
        assertEquals(emptyList<Any>(), again.fingerprints)
        assertTrue(again.stamp === first.stamp)

        // A key stored again under the name drops the registration; the next one has a new stamp.
        // The profile still names the key, so the new one goes in through the vault.
        vault.delete("k")
        assertNull(targets.currentStamp(profile.id))
        val made = makeEd25519Key("phone key")
        check(vault.store("k", made.privateOpenssh) == KeyVault.StoreResult.Inserted)
        val newLine = made.publicLine
        val third = targets.ensure(profiles.get(profile.id)!!)
        assertEquals(listOf(fingerprintOf(newLine)), third.fingerprints.map { it.fingerprint })
        assertTrue(third.stamp !== first.stamp)
        assertTrue(third.stamp === targets.currentStamp(profile.id))

        assertTrue(targets.forget(profile.id))
        assertNull(targets.currentStamp(profile.id))
    }

    @Test
    fun ensureWrapsAProfileStoreFailure() {
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        val profile = profiles.add("box", listOf("locked"))
        val file = File(profiles.dir, SshProfiles.FILE_NAME)
        // The profile file stops reading while the passphrase is asked, so the read again before
        // registering fails. A folder at its name cannot be read, and such a failure does not set
        // the file aside.
        val failed =
            failure {
                targets.ensure(profile) {
                    check(file.delete() && file.mkdir())
                    "test passphrase".toCharArray()
                }
            }
        assertEquals(SshTargetException.Kind.ProfileStore, failed.kind)
        assertEquals("box", failed.subject)
        assertTrue(failed.cause is SshProfileException)
        assertEquals(emptyMap<String, Any>(), registered())
        maker.checkClosed()
    }

    @Test
    fun aRenamedProfileLeavesOnlyItsNewAlias() {
        keys.make("k", "c")
        val profile = profiles.add("box", listOf("k"))
        targets.ensure(profile)
        val renamed = profiles.renamed(profile.id, "box-2")!!
        targets.ensure(renamed)
        assertEquals(listOf("box-2"), registered().keys.toList())

        assertTrue(targets.forget(profile.id))
        assertEquals(emptyMap<String, Any>(), registered())
        assertTrue(!targets.forget(profile.id))
    }

    @Test
    fun anOldAliasAnotherProfileNowUsesStaysRegistered() {
        val a = keys.make("a", "a").publicLine!!
        val b = keys.make("b", "b").publicLine!!
        val first = profiles.add("box", listOf("a"))
        targets.ensure(first)
        val moved = profiles.renamed(first.id, "box-2")!!
        val second = profiles.add("box", listOf("b"))
        targets.ensure(second)
        assertEquals(listOf(fingerprintOf(b)), registeredKeys("box"))

        targets.ensure(moved)
        assertEquals(setOf("box", "box-2"), registered().keys)
        assertEquals(listOf(fingerprintOf(b)), registeredKeys("box"))
        assertEquals(listOf(fingerprintOf(a)), registeredKeys("box-2"))

        assertTrue(targets.forget(moved.id))
        assertEquals(listOf("box"), registered().keys.toList())
        assertEquals(emptyList<Any>(), targets.ensure(second).fingerprints)
        maker.checkClosed()
    }

    @Test
    fun twoProfilesThatSwapTheirAliasesKeepBoth() {
        val a = keys.make("a", "a").publicLine!!
        val b = keys.make("b", "b").publicLine!!
        val first = profiles.add("box", listOf("a"))
        val second = profiles.add("box-2", listOf("b"))
        targets.ensure(first)
        targets.ensure(second)

        checkNotNull(profiles.renamed(first.id, "box-swap"))
        val secondSwapped = profiles.renamed(second.id, "box")!!
        val firstSwapped = profiles.renamed(first.id, "box-2")!!
        targets.ensure(firstSwapped)
        targets.ensure(secondSwapped)
        assertEquals(setOf("box", "box-2"), registered().keys)
        assertEquals(listOf(fingerprintOf(b)), registeredKeys("box"))
        assertEquals(listOf(fingerprintOf(a)), registeredKeys("box-2"))

        // A key change drops only the registration that uses the key now.
        check(vault.delete("b").removed)
        assertEquals(listOf("box-2"), registered().keys.toList())
        assertEquals(listOf(fingerprintOf(a)), registeredKeys("box-2"))
        maker.checkClosed()
    }

    @Test
    fun anAliasThatReadsAsAnotherDestinationIsRefused() {
        val cases =
            listOf(
                "me@box" to AliasDestinationProblem.HAS_AT,
                "ssh://box" to AliasDestinationProblem.SSH_URI,
                "-oProxyCommand=x" to AliasDestinationProblem.LEADING_DASH,
                "edge\$prod" to AliasDestinationProblem.FORBIDDEN_CHARACTER,
                "edge;prod" to AliasDestinationProblem.FORBIDDEN_CHARACTER,
            )
        for ((name, problem) in cases) {
            val profile = profiles.add(name)
            val refused = failure { targets.ensure(profile) }
            assertEquals(name, SshTargetException.Kind.AliasNotDestination, refused.kind)
            assertEquals(name, problem, refused.aliasProblem)
        }
        assertEquals(emptyMap<String, Any>(), registered())
        assertEquals(0, maker.made.size)
    }

    /** Pieces of the test keys and the passphrase that must not show up anywhere they are searched. */
    private val secrets: List<String>
        get() =
            listOf(
                // A line of each key body that holds the private part.
                SshKeyFixtures.OPENSSH_PLAIN.lines()[4],
                SshKeyFixtures.OPENSSH_LOCKED.lines()[4],
                SshKeyFixtures.PEM_EC.lines()[1],
                "PRIVATE KEY",
                "test passphrase",
                "wrong-pass-7",
            )

    /** The paths under [root] that hold a byte or char array, a key handle or a string with a secret. */
    private fun keyMaterialIn(root: Any): List<String> {
        val found = mutableListOf<String>()
        val seen = IdentityHashMap<Any, Unit>()

        fun walk(
            value: Any?,
            path: String,
        ) {
            if (value == null || seen.put(value, Unit) != null) return
            when (value) {
                is ByteArray, is CharArray, is SshKey -> {
                    found += "$path: ${value.javaClass.simpleName}"
                }

                is String -> {
                    if (secrets.any { it in value }) found += path
                }

                is Map<*, *> -> {
                    value.keys.forEach { walk(it, "$path.key") }
                    value.forEach { (k, v) -> walk(v, "$path[$k]") }
                }

                is Iterable<*> -> {
                    value.forEachIndexed { i, v -> walk(v, "$path[$i]") }
                }

                else -> {
                    // Only this class and what it made; the library, vault and profile objects are not.
                    val type = value.javaClass
                    val base = SshTargets::class.java.name
                    if (type.name != base && !type.name.startsWith("$base$")) return
                    for (field in type.declaredFields) {
                        if (Modifier.isStatic(field.modifiers)) continue
                        field.isAccessible = true
                        walk(field.get(value), "$path.${field.name}")
                    }
                }
            }
        }
        walk(root, "root")
        Log.i(TAG, "objects walked: ${seen.size}")
        return found
    }

    @Test
    fun noKeyMaterialIsKeptInTheTargetsObject() {
        keys.make("k", "c")
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        targets.ensure(profiles.add("box", listOf("k", "locked"))) { "test passphrase".toCharArray() }

        assertEquals(emptyList<String>(), keyMaterialIn(targets))
        // The same walk finds a secret put in the registrations, through the object's own fields.
        val field = SshTargets::class.java.getDeclaredField("registered").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val registrations = field.get(targets) as HashMap<String, Any>
        val planted = "x" + SshKeyFixtures.OPENSSH_PLAIN.lines()[4]
        registrations[planted] = registrations.values.single()
        try {
            assertEquals(listOf("root.registered.key"), keyMaterialIn(targets))
        } finally {
            registrations.remove(planted)
        }
        assertEquals(emptyList<String>(), keyMaterialIn(targets))
    }

    @Test
    fun noKeyTextOrPassphraseIsInTheTargetsOrTheFailures() {
        keys.make("k", "c")
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        check(vault.store("text", "not a key".toByteArray()) == KeyVault.StoreResult.Inserted)
        targets.ensure(profiles.add("box", listOf("k", "locked"))) { "test passphrase".toCharArray() }
        val failures =
            listOf(
                failure { targets.ensure(profiles.add("a", listOf("locked"))) },
                failure { targets.ensure(profiles.add("b", listOf("locked"))) { "wrong-pass-7".toCharArray() } },
                failure { targets.ensure(profiles.add("c", listOf("text"))) },
                failure { targets.ensure(profiles.add("d", listOf("none"))) },
            )
        val texts =
            entry.net.sshTargets().map { it.toString() } +
                failures.flatMap { listOf(it.toString(), it.cause?.toString().orEmpty()) }
        Log.i(TAG, "searched: ${texts.size} texts, ${texts.sumOf { it.length }} chars")
        assertEquals(emptyList<String>(), texts.filter { text -> secrets.any { it in text } })
        // The same search finds a secret in a text made to hold one.
        val made = texts + "made: test passphrase"
        assertEquals(1, made.count { text -> secrets.any { it in text } })
    }

    private companion object {
        const val TAG = "SshTargetsTest"
    }
}
