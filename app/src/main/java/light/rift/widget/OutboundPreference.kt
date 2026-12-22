package light.rift.widget

import android.content.Context
import android.util.AttributeSet
import light.rift.R
import light.rift.core.ui.SimpleMenuPreference
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.database.RiftDatabase
import light.rift.fmt.outboundGroupId

/** Where an outbound row's summary text comes from, by stored value. */
internal enum class OutboundSummarySource {
    /** Value "3": a specific profile, named in the summary. */
    PROFILE,

    /** Value "4": a whole group, named in the summary. */
    GROUP,

    /** Anything else: the plain entry label. */
    ENTRY,
    ;

    companion object {
        fun of(value: String?): OutboundSummarySource = when (value) {
            "3" -> PROFILE
            "4" -> GROUP
            else -> ENTRY
        }
    }
}

/**
 * Outbound picker for a route/group. The stored value is one of
 * `R.array.outbound_value`; for the profile/group choices the chosen
 * target's id sits beside it under `"<key>Long"` and the summary shows
 * that target's name instead of the generic entry label. If the target
 * has since been deleted the summary falls back to the entry label.
 */
class OutboundPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = R.attr.dropdownPreferenceStyle
) : SimpleMenuPreference(context, attrs, defStyle, 0) {

    init {
        setEntries(R.array.outbound_entry)
        setEntryValues(R.array.outbound_value)
    }

    override fun getSummary(): CharSequence? {
        when (OutboundSummarySource.of(value)) {
            OutboundSummarySource.PROFILE -> profileSummary()?.let { return it }
            OutboundSummarySource.GROUP -> groupSummary()?.let { return it }
            OutboundSummarySource.ENTRY -> Unit
        }
        return super.getSummary()
    }

    /** Id of the picked profile/group target stored next to this row. */
    private fun targetId(): Long =
        DataStore.profileCacheStore.getLong(key + "Long") ?: 0

    private fun profileSummary(): CharSequence? {
        val profileId = targetId()
        if (profileId <= 0) return null
        return ProfileManager.getProfile(profileId)?.displayName()
    }

    private fun groupSummary(): CharSequence? {
        // Group rules show the group name, resolved synchronously here
        // (small table, same as the ProfileManager lookup above).
        val groupId = outboundGroupId(targetId()) ?: return null
        val name = RiftDatabase.groupDao.getById(groupId)?.displayName() ?: return null
        return context.getString(R.string.route_group_name, name)
    }
}
