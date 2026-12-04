package dev.tasty.android.net

/**
 * The passphrase screen of the whole process ([SshConnections.passphraseScreen]): it passes each
 * request on to the screen attached now. With no screen the request gets no passphrase at once,
 * as the open does not wait on a screen the user cannot see.
 *
 * A screen that is made again at once (the activity turned, or took another language) hands the
 * request on ([handOver]): it waits for the next screen, which shows it, and its time goes on
 * counting. [detach] ends it with no passphrase.
 *
 * The screen's [PassphraseScreen.show] and [PassphraseScreen.hide] are called in the relay's lock,
 * so they are to return at once; the screens of the app only set a state the UI reads.
 */
class PassphraseRelay : PassphraseScreen {
    private val lock = Any()

    // Guarded by lock.
    private var screen: PassphraseScreen? = null
    private var handingOver = false
    private var current: PassphraseRequest? = null

    /** The request shown or waiting for the next screen, or null; for tests. */
    internal val request: PassphraseRequest? get() = synchronized(lock) { current }

    override fun show(request: PassphraseRequest) {
        val shown =
            synchronized(lock) {
                val target = screen
                when {
                    target != null -> {
                        current = request
                        target.show(request)
                        true
                    }

                    handingOver -> {
                        current = request
                        true
                    }

                    else -> {
                        false
                    }
                }
            }
        if (!shown) request.dismiss()
    }

    override fun hide(request: PassphraseRequest) {
        synchronized(lock) {
            if (current === request) current = null
            screen?.hide(request)
        }
    }

    /** Shows the next requests on [screen], and the one handed on, if any. */
    fun attach(screen: PassphraseScreen) {
        synchronized(lock) {
            this.screen = screen
            handingOver = false
            current?.let(screen::show)
        }
    }

    /** Detaches [screen] when it is the one attached; its request gets no passphrase. */
    fun detach(screen: PassphraseScreen) {
        val dropped =
            synchronized(lock) {
                if (this.screen !== screen) return
                this.screen = null
                handingOver = false
                current?.also {
                    current = null
                    screen.hide(it)
                }
            }
        dropped?.dismiss()
    }

    /**
     * Detaches [screen] when it is the one attached and keeps its request for the screen that
     * attaches next, for a screen that is made again at once.
     */
    fun handOver(screen: PassphraseScreen) {
        synchronized(lock) {
            if (this.screen !== screen) return
            this.screen = null
            handingOver = true
            current?.let(screen::hide)
        }
    }
}
