package light.rift.ktx

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import light.rift.R

/** Builds a simple error dialog: title, message and a single OK button. */
fun Context.alert(text: String): AlertDialog =
    RiftAlertDialogBuilder(this)
        .setTitle(R.string.error_title)
        .setMessage(text)
        .setPositiveButton(android.R.string.ok, null)
        .create()

fun Fragment.alert(text: String) = requireContext().alert(text)

/** Shows the dialog unless its host activity is already finishing or gone. */
fun AlertDialog.tryToShow() {
    try {
        // The builder wraps the activity in a ContextThemeWrapper, so
        // `context as Activity` always throws and the dialog never shows
        // (-93: AssetsActivity "takes effect" dialog silently missing x3).
        // Walk up the wrapper chain to find the host activity.
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                if (!ctx.isFinishing) show()
                return
            }
            ctx = ctx.baseContext
        }
    } catch (e: Exception) {
        Logs.e(e)
    }
}
