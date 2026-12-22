package light.rift.widget

import android.content.Context
import android.util.AttributeSet
import androidx.preference.Preference
import light.rift.R
import light.rift.database.DataStore
import light.rift.ktx.app
import light.rift.utils.PackageCache

/**
 * Summary text for the per-app routing row, as a pure decision so the
 * thresholds can be unit-tested without a device: no apps reads as
 * "not set", up to five apps are named one per line, anything longer
 * collapses to a count.
 */
internal object AppListSummaryText {

    const val MAX_NAMED_APPS = 5

    fun of(
        labels: List<CharSequence>,
        notSetText: CharSequence,
        countText: (Int) -> CharSequence,
    ): CharSequence = when {
        labels.isEmpty() -> notSetText
        labels.size <= MAX_NAMED_APPS -> labels.joinToString("\n")
        else -> countText(labels.size)
    }
}

/**
 * Preference row that summarises the per-app routing list. The stored
 * value itself lives in [DataStore.routePackages] (one package name per
 * line); this row only renders it.
 */
class AppListPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.preferenceStyle,
    defStyleRes: Int = 0,
) : Preference(context, attrs, defStyleAttr, defStyleRes) {

    override fun getSummary(): CharSequence {
        val labels = DataStore.routePackages
            .split("\n")
            .filter { it.isNotBlank() }
            .map { packageName -> labelFor(packageName) }
        return AppListSummaryText.of(
            labels,
            notSetText = context.getString(androidx.preference.R.string.not_set),
            countText = { count -> context.getString(R.string.apps_message, count) },
        )
    }

    /** Human-readable label for a package, falling back to the raw name. */
    private fun labelFor(packageName: String): CharSequence {
        val manager = app.packageManager
        val installed = PackageCache.installedPackages[packageName]
            ?.applicationInfo?.loadLabel(manager)
        return installed ?: packageName
    }

    /** Refresh the summary after the app list changed. */
    fun postUpdate() {
        notifyChanged()
    }
}
