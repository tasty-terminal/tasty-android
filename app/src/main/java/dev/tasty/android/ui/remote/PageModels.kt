package dev.tasty.android.ui.remote

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID

/** The state of one remote page that outlives a recreation of the activity; [end] stops its work. */
interface PageModel {
    fun end()
}

/**
 * The models of the remote pages, kept across a recreation of the activity: a page takes its
 * model by a key it keeps and drops it when it leaves for good ([rememberPageModel]).
 */
class PageModels : ViewModel() {
    private val models = HashMap<String, PageModel>()

    /** The model of the page [key], made with [make] the first time. */
    fun <M : PageModel> model(
        key: String,
        make: () -> M,
    ): M =
        synchronized(models) {
            @Suppress("UNCHECKED_CAST")
            models.getOrPut(key, make) as M
        }

    /** Ends and forgets the model of the page [key]. */
    fun drop(key: String) {
        synchronized(models) { models.remove(key) }?.end()
    }

    override fun onCleared() {
        val all = synchronized(models) { models.values.toList().also { models.clear() } }
        all.forEach(PageModel::end)
    }
}

/**
 * The model of the page this is called from: the same one after a recreation of the activity,
 * made with [make] the first time, and ended when the page leaves for good.
 */
@Composable
fun <M : PageModel> rememberPageModel(make: () -> M): M {
    val activity = LocalActivity.current
    val models: PageModels = viewModel()
    val key = rememberSaveable { UUID.randomUUID().toString() }
    val model = remember(key) { models.model(key, make) }
    DisposableEffect(model) {
        onDispose { if (activity?.isChangingConfigurations != true) models.drop(key) }
    }
    return model
}
