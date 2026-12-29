package dev.tasty.android.pairing

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.DeviceIdentity
import dev.tasty.android.net.pairing.ApprovalDenied
import dev.tasty.android.net.pairing.PairedHost
import dev.tasty.android.net.pairing.PairingInvite
import dev.tasty.android.net.pairing.PairingRecord
import dev.tasty.android.net.pairing.requestApproval
import dev.tasty.android.net.pairing.withLink
import dev.tasty.android.ui.rightClickAsLongPress
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uniffi.tasty_net.CancelHandle
import uniffi.tasty_net.FrameTag
import java.io.File
import java.net.Socket
import java.time.Instant
import java.util.UUID

internal fun decodeQr(
    context: Context,
    uri: Uri,
): String {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val image =
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) + 2047) / 2048)
        }
    val pixels = IntArray(image.width * image.height)
    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
    val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels)))
    return QRCodeReader().decode(bitmap).text
}

internal suspend fun verifyEcho(
    host: PairedHost,
    dir: File,
    cancel: CancelHandle,
) {
    host.withLink(dir, cancel) { link ->
        suspendCancellableCoroutine<Unit> { result ->
            result.invokeOnCancellation { link.forceClose() }
            result.resumeWith(
                runCatching {
                    link.ordered().use { channel ->
                        check(channel.readFrame().tag == FrameTag.CONTROL)
                        val payload = UUID.randomUUID().toString().toByteArray()
                        channel.writeFrame(FrameTag.DATA, payload)
                        val echo = channel.readFrame()
                        check(echo.tag == FrameTag.DATA && echo.payload.contentEquals(payload))
                        channel.halfClose()
                    }
                },
            )
        }
    }
}

/** Standalone debug launcher. It never accepts an invitation from an exported intent. */
class PairingActivity : ComponentActivity() {
    private var invite by mutableStateOf<PairingInvite?>(null)
    private var saved by mutableStateOf<PairedHost?>(null)
    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var localId by mutableStateOf("")
    private val record by lazy { PairingRecord(noBackupFilesDir) }
    private var worker: Job? = null
    private var socket: Socket? = null
    private var cancel: CancelHandle? = null
    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) connect() else status = getString(R.string.pairing_lab_permission_needed)
        }
    private val scan =
        registerForActivityResult(ScanContract()) { result ->
            result.contents?.let { readInvite { it } }
        }
    private val image =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) readInvite { decodeQr(this, uri) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            MaterialTheme {
                Surface {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .safeDrawingPadding()
                            .verticalScroll(
                                rememberScrollState(),
                            ).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            stringResource(R.string.pairing_lab_title),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Text(stringResource(R.string.pairing_lab_intro))
                        Text(stringResource(R.string.pairing_lab_this_device, localId.take(12)))
                        val button = Modifier.rightClickAsLongPress()
                        val pending = invite
                        val host = pending?.host ?: saved
                        if (host != null) {
                            Text(stringResource(R.string.pairing_lab_host, host.address, host.deviceId.take(12)))
                        }
                        if (busy) {
                            OutlinedButton(
                                modifier = button,
                                onClick = { stop() },
                            ) { Text(stringResource(R.string.pairing_lab_cancel)) }
                        } else if (localId.isNotEmpty()) {
                            if (host != null) {
                                Button(modifier = button, onClick = { askPermission() }) {
                                    val request = R.string.pairing_lab_request
                                    val reconnect = R.string.pairing_lab_reconnect
                                    Text(stringResource(if (pending != null) request else reconnect))
                                }
                                OutlinedButton(modifier = button, onClick = {
                                    if (pending != null) {
                                        invite = null
                                    } else {
                                        record.forget()
                                        saved = null
                                    }
                                    status = ""
                                }) {
                                    val drop = R.string.pairing_lab_drop_invite
                                    val forget = R.string.pairing_lab_forget
                                    Text(stringResource(if (pending != null) drop else forget))
                                }
                            } else {
                                Button(modifier = button, onClick = {
                                    scan.launch(
                                        ScanOptions()
                                            .setCaptureActivity(PairingScanActivity::class.java)
                                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                            .setBeepEnabled(false)
                                            .setPrompt(getString(R.string.pairing_lab_scan_prompt)),
                                    )
                                }) { Text(stringResource(R.string.pairing_lab_scan)) }
                                OutlinedButton(modifier = button, onClick = { image.launch("image/*") }) {
                                    Text(stringResource(R.string.pairing_lab_open_image))
                                }
                            }
                        }
                        Text(status)
                        if (!busy) {
                            OutlinedButton(modifier = button, onClick = { finish() }) {
                                Text(stringResource(R.string.pairing_lab_close))
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            try {
                val id = DeviceIdentity.forApp(applicationContext).deviceId()
                saved =
                    withContext(Dispatchers.IO) {
                        record.load()
                    }
                localId = id
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = getString(R.string.pairing_lab_identity_failed)
            }
        }
    }

    private fun readInvite(read: () -> String) {
        worker =
            lifecycleScope.launch {
                busy = true
                try {
                    invite = withContext(Dispatchers.IO) { PairingInvite.parse(read(), Instant.now().epochSecond) }
                    status = getString(R.string.pairing_lab_check_host)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status = getString(R.string.pairing_lab_bad_invite)
                } finally {
                    busy = false
                }
            }
    }

    private fun askPermission() {
        val gate = AndroidLocalNetworkPermission(this)
        if (gate.required() && !gate.granted()) permission.launch(AndroidLocalNetworkPermission.NAME) else connect()
    }

    private fun connect() {
        val pending = invite
        val host = pending?.host ?: saved ?: return
        if (busy) return
        busy = true
        val handle = CancelHandle()
        cancel = handle
        worker =
            lifecycleScope.launch {
                try {
                    if (pending != null) {
                        status = getString(R.string.pairing_lab_approve_on_host)
                        val approval = Socket()
                        socket = approval
                        withContext(Dispatchers.IO) { approval.use { requestApproval(pending, localId, it) } }
                    }
                    status = getString(R.string.pairing_lab_verifying)
                    withContext(Dispatchers.IO) {
                        verifyEcho(host, File(noBackupFilesDir, DeviceIdentity.KEY_DIR_NAME), handle)
                        ensureActive()
                        if (pending != null) record.store(host)
                    }
                    saved = host
                    status = getString(R.string.pairing_lab_verified)
                } catch (_: ApprovalDenied) {
                    status = getString(R.string.pairing_lab_denied)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = failureText(e)
                } finally {
                    invite = null
                    cancel = null
                    socket = null
                    handle.close()
                    busy = false
                }
            }
    }

    /** Closing the socket or the link to stop the work also fails it, so a stopped check is not a failure. */
    private fun failureText(e: Exception): String =
        if (worker?.isCancelled == true) {
            getString(R.string.pairing_lab_cancelled)
        } else {
            getString(R.string.pairing_lab_failed, e.javaClass.simpleName)
        }

    /** The cancellation ends the work without a word in [status], so it is set here. */
    private fun stop() {
        status = getString(R.string.pairing_lab_cancelled)
        worker?.cancel()
        cancel?.cancel()
        socket?.close()
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }
}
