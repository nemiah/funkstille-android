package de.nemiah.funkstille

import android.view.View
import androidx.core.view.WindowInsetsCompat

/** Keep a view above the soft keyboard. Android 15 enforces edge-to-edge,
 *  which breaks the classic `adjustResize` window resize — the IME height
 *  arrives as WindowInsets instead. This helper applies that height as
 *  bottom padding so the (centered) layout rides up over the keyboard. */
fun applyImeInsetPadding(view: View) {
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
        val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        android.util.Log.i(
            "ImeDebug",
            "insets ime=$imeBottom sys=${insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom}",
        )
        v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, imeBottom)
        insets
    }
    // some layouts never dispatch again after attach — request one
    view.requestApplyInsets()
}
