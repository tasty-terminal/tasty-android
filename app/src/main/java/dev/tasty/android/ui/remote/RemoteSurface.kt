package dev.tasty.android.ui.remote

import android.content.Context
import androidx.annotation.MainThread
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocFrame
import dev.tasty.android.remote.viewer.DocListener
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import kotlinx.coroutines.flow.StateFlow

/**
 * What a surface that shows something of a remote host holds. It lives as long as the surface, also
 * while another tab shows and across a recreation of the activity. Make, start and end it on the
 * main thread.
 */
sealed interface RemoteSurface {
    /** The profile of the host. */
    val profileId: String

    /** The host's alias as last read, empty before: the head names a host deleted since by it. */
    var alias: String

    /** True once a cancel closed what the surface shows: the surface closes. */
    val closed: StateFlow<Boolean>

    fun start()

    /** Ends what it holds; its session closes off the main thread. */
    @MainThread
    fun end()
}

/** An Explorer surface. */
class ExplorerSurface(
    override val profileId: String,
    val model: ExplorerModel,
) : RemoteSurface {
    override var alias = ""

    override val closed get() = model.closed

    override fun start() = model.start()

    override fun end() = Thread(model::end).start()
}

/** A viewer surface of [file]: an image or a document. */
class ViewerSurface(
    private val app: Context,
    override val profileId: String,
    val file: ViewerFile,
    val model: FileViewer,
) : RemoteSurface {
    private var shown: DocDrawn? = null
    private var frame: DocFrame? = null

    override var alias = ""

    override val closed get() = model.closed

    override fun start() = model.start()

    /**
     * The frame that shows [drawn], made the first time it is asked for and kept until another
     * document takes its place, [dropFrame] or [end]. It reads the document's resources through the
     * model and tells it what it saw and which link was tapped. Once the document is there it goes
     * to the place the file was opened at ([ViewerFile.target]).
     */
    @MainThread
    fun frameOf(drawn: DocDrawn): DocFrame {
        frame?.takeIf { shown === drawn }?.let { return it }
        dropFrame()
        val doc = model as DocViewerModel
        var target = file.target?.takeIf { it in drawn.targets }
        val listener =
            object : DocListener {
                override fun resource(resource: DocResource): DocReply = doc.resource(resource)

                override fun linkTapped(url: String) {
                    frame?.linkOf(url)?.let(doc::tapLink)
                }

                override fun observed(event: DocEvent) {
                    doc.observed(event)
                    // Told on the main thread, unlike the requests.
                    if (event is DocEvent.PageFinished) {
                        target?.let { frame?.goTo(it) }
                        target = null
                    }
                }
            }
        // It outlives the activity, so it is made with the app's context.
        return DocFrame(app, listener).also {
            frame = it
            shown = drawn
            it.show(drawn.page)
        }
    }

    /** Moves the document shown to the element whose id is [id], or to its top when null. */
    @MainThread
    fun goTo(id: String?) {
        frame?.goTo(id)
    }

    /** Closes the frame of the document that no longer shows. */
    @MainThread
    fun dropFrame() {
        frame?.close()
        frame = null
        shown = null
    }

    override fun end() {
        dropFrame()
        Thread(model::end).start()
    }
}
