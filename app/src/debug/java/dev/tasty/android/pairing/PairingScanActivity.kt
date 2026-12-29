package dev.tasty.android.pairing

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import io.github.tasty_terminal.tasty.R

/** The scanner of the library with a cancel button, so that the lab can be reached again from the screen itself. */
class PairingScanActivity : CaptureActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }

    override fun initializeContent(): DecoratedBarcodeView {
        val scanner = super.initializeContent()
        val button =
            Button(this).apply {
                setText(R.string.pairing_lab_cancel)
                setOnClickListener { finish() }
                setOnContextClickListener { true }
            }
        val overlay = FrameLayout(this)
        overlay.addView(button, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        ViewCompat.setOnApplyWindowInsetsListener(overlay) { view, insets ->
            val bars = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val safe = insets.getInsets(bars)
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        addContentView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return scanner
    }
}
