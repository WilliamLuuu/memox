package cool.hin.memox.presentation.activity.main.fragment.settings

import android.app.Application
import android.content.ContextWrapper
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import cool.hin.memox.R
import cool.hin.memox.data.sync.SyncFailure
import cool.hin.memox.data.sync.SyncJournal
import cool.hin.memox.data.sync.SyncResult
import cool.hin.memox.databinding.DialogSyncCenterBinding
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_NONE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/** Keep one manual sync per host across configuration changes and reopening the sheet. */
internal class ManualSyncModel(
    private val sync: suspend (ContextWrapper) -> SyncResult = SyncJournal::sync,
) : ViewModel() {
    private val busy = MutableLiveData(false)
    val running: LiveData<Boolean> = busy

    fun start(application: Application) {
        if (busy.value == true) return
        busy.value = true
        viewModelScope.launch {
            try {
                sync(application)
            } finally {
                busy.value = false
            }
        }
    }
}

class SyncCenterDialog : BottomSheetDialogFragment() {
    private val model: ManualSyncModel by activityViewModels()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.dialog_sync_center, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = DialogSyncCenterBinding.bind(view)
        ViewCompat.setAccessibilityPaneTitle(view, getString(R.string.sync_center_title))
        ViewCompat.setAccessibilityHeading(ui.syncTitle, true)
        ui.syncClose.setOnClickListener { dismiss() }
        ui.syncNow.setOnClickListener {
            if (it.isEnabled) model.start(requireActivity().application)
        }
        ui.syncLazyAttachments.setOnCheckedChangeListener { button, enabled ->
            if (SyncJournal.lazyAttachments(button.context) != enabled) {
                SyncJournal.setLazyAttachments(button.context, enabled)
            }
        }
        ui.syncHistory.setOnClickListener {
            if (it.isEnabled && !childFragmentManager.isStateSaved &&
                childFragmentManager.findFragmentByTag(HISTORY_TAG) == null
            ) {
                GitHubHistoryDialog().showNow(childFragmentManager, HISTORY_TAG)
            }
        }
        val prefs = MemoXPreferences.getInstance(requireContext())
        prefs.syncProvider.observe(viewLifecycleOwner) { ui.render() }
        SyncJournal.updates.observe(viewLifecycleOwner) { ui.render() }
        model.running.observe(viewLifecycleOwner) { ui.render() }
    }

    override fun onStart() {
        super.onStart()
        (requireDialog() as BottomSheetDialog).behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    private fun DialogSyncCenterBinding.render() {
        val context = root.context
        val provider = SyncJournal.active(context)
        val running = model.running.value == true
        val report = SyncJournal.latest(context)
        val failure = report?.failure
        syncProvider.setText(when (provider) {
            PROVIDER_WEBDAV -> R.string.webdav_sync
            PROVIDER_ONEDRIVE -> R.string.onedrive_sync
            PROVIDER_GITHUB -> R.string.github_sync
            else -> R.string.sync_center_disconnected
        })
        syncResult.isVisible = provider != PROVIDER_NONE
        syncResult.text = if (report == null) {
            getString(R.string.sync_center_no_report)
        } else {
            val time = DateFormat.getDateTimeInstance().format(Date(report.timestamp))
            getString(if (failure == null) R.string.sync_center_success else R.string.sync_center_failed, time)
        }
        syncFailure.isVisible = failure != null
        if (failure != null) {
            syncFailure.setText(when (failure) {
                SyncFailure.NETWORK -> R.string.sync_center_network
                SyncFailure.AUTH -> R.string.sync_center_auth
                SyncFailure.CONFLICT -> R.string.sync_center_conflict
                SyncFailure.DATA -> R.string.sync_center_data
                SyncFailure.LIMIT -> R.string.sync_center_limit
                SyncFailure.OTHER -> R.string.sync_center_other
            })
        }
        syncNotes.isVisible = report != null
        syncTraffic.isVisible = report != null
        if (report != null) {
            syncNotes.text = getString(R.string.sync_center_notes, report.uploaded, report.downloaded)
            syncTraffic.text = getString(
                R.string.sync_center_traffic,
                Formatter.formatFileSize(context, report.sentBytes),
                Formatter.formatFileSize(context, report.receivedBytes),
            )
        }
        syncNow.isEnabled = !running && provider != PROVIDER_NONE
        syncNow.setText(when {
            running -> R.string.webdav_syncing
            failure != null -> R.string.sync_center_retry
            else -> R.string.sync_center_now
        })
        val interval = SyncJournal.intervalMinutes(context)
        syncSchedule.text = if (interval == 0) {
            getString(R.string.sync_center_off)
        } else {
            getString(R.string.sync_center_interval, interval)
        }
        syncLazyAttachments.isChecked = SyncJournal.lazyAttachments(context)
        syncLazyAttachments.isEnabled = !running
        syncHistory.isVisible = provider == PROVIDER_GITHUB
        syncHistory.isEnabled = !running
    }

    companion object {
        private const val TAG = "SyncCenterDialog"
        private const val HISTORY_TAG = "GitHubHistoryDialog"

        internal fun open(manager: FragmentManager) {
            if (!manager.isStateSaved && manager.findFragmentByTag(TAG) == null) {
                SyncCenterDialog().showNow(manager, TAG)
            }
        }
    }
}
