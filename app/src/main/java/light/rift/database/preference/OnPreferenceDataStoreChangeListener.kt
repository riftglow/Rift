package light.rift.database.preference

import androidx.preference.PreferenceDataStore

/**
 * Observer for writes inside a [PreferenceDataStore]. Screens that
 * mirror store values (the profile editor, the settings page) register
 * one to learn that a key they care about was just written — for
 * example to mark themselves dirty or to schedule a backup — without
 * polling the store.
 */
interface OnPreferenceDataStoreChangeListener {

    /** [key] in [store] has been written; the new value is already readable. */
    fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String)
}
