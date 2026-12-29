package cool.hin.memox.presentation.activity.main.fragment.settings

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cool.hin.memox.R
import cool.hin.memox.data.sync.SyncResult
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.data.sync.github.GitHubClient
import cool.hin.memox.databinding.DialogGithubSettingsBinding
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun TextView.observeGitHubStatus(owner: LifecycleOwner, prefs: MemoXPreferences) {
    fun update() {
        val last = prefs.githubLastSyncTime.value
        text = when {
            !prefs.githubSyncEnabled.value -> context.getString(R.string.disabled)
            prefs.githubSyncFailed.value -> context.getString(R.string.sync_last_failure)
            last == 0L -> context.getString(R.string.webdav_last_sync_never)
            else -> context.getString(R.string.webdav_last_sync, DateFormat.getDateTimeInstance().format(Date(last)))
        }
    }
    prefs.githubSyncEnabled.observe(owner) { update() }
    prefs.githubLastSyncTime.observe(owner) { update() }
    prefs.githubSyncFailed.observe(owner) { update() }
}

/** Keep workers from reading a replacement token together with the old repository. */
internal suspend fun MemoXPreferences.saveGitHubConfiguration(
    context: Context,
    repository: String,
    branch: String,
    replacement: String,
    autoSync: Boolean,
    writeToken: (String) -> Unit = { githubToken.save(it) },
): Boolean = V2SyncService.withWriter {
    if (replacement.isNotEmpty()) {
        try {
            writeToken(replacement)
        } catch (_: Exception) {
            return@withWriter false
        }
    }
    if (repository != githubRepository.value || branch != githubBranch.value) {
        githubRepository.save(repository)
        githubBranch.save(branch)
        githubLastSyncTime.save(0L)
        githubSyncFailed.save(false)
    }
    SyncRouter.configure(context, PROVIDER_GITHUB, enabled = true, autoSync = autoSync)
    true
}

class GitHubSettingsDialog : DialogFragment() {
    private val prefs by lazy { MemoXPreferences.getInstance(requireContext()) }
    private var operation: Job? = null
    private enum class Action { TEST, SAVE, SYNC, CLEAR }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val form = DialogGithubSettingsBinding.inflate(LayoutInflater.from(requireContext()))
        val alert = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.github_sync)
            .setView(form.root)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        alert.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        with(form) {
            githubRepositoryInput.setText(prefs.githubRepository.value)
            githubBranchInput.setText(prefs.githubBranch.value)
            githubSyncEnabledSwitch.isChecked = prefs.githubSyncEnabled.value
            githubAutoSyncSwitch.isChecked = prefs.githubAutoSync.value
            githubSyncEnabledSwitch.setOnCheckedChangeListener { _, enabled ->
                if (!enabled) githubAutoSyncSwitch.isChecked = false
                updateControls(false)
            }
            updateControls(false)
            updateTokenHint()
            updateLastSync()
            if (prefs.githubSyncFailed.value) githubStatusText.setText(R.string.sync_last_failure)
            githubTestConnectionButton.setOnClickListener { runAction(Action.TEST, alert) }
            githubSyncNowButton.setOnClickListener { runAction(Action.SYNC, alert) }
            githubClearTokenButton.setOnClickListener { runAction(Action.CLEAR, alert) }
            alert.setOnShowListener {
                alert.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                    runAction(Action.SAVE, alert)
                }
            }
        }
        return alert
    }

    override fun onDestroyView() {
        operation?.cancel()
        operation = null
        super.onDestroyView()
    }

    private fun DialogGithubSettingsBinding.updateControls(busy: Boolean) {
        val enabled = githubSyncEnabledSwitch.isChecked
        githubSyncEnabledSwitch.isEnabled = !busy
        githubAutoSyncSwitch.isEnabled = enabled && !busy
        githubSyncNowButton.isEnabled = enabled && !busy
        githubTestConnectionButton.isEnabled = !busy
        githubClearTokenButton.isEnabled = !busy
        githubRepositoryInput.isEnabled = !busy
        githubBranchInput.isEnabled = !busy
        githubTokenInput.isEnabled = !busy
        providerSwitchHint.isVisible = enabled && prefs.syncProvider.value.isNotEmpty() &&
            prefs.syncProvider.value != PROVIDER_GITHUB
    }

    private fun DialogGithubSettingsBinding.updateTokenHint() {
        // Never put a stored token in the view hierarchy, including after rotation.
        if (prefs.githubRepository.value.isEmpty()) {
            githubTokenLayout.helperText = null
            githubClearTokenButton.isVisible = false
            return
        }
        githubClearTokenButton.isVisible = true
        githubTokenLayout.helperText = getString(R.string.github_token_saved)
    }

    private fun DialogGithubSettingsBinding.updateLastSync() {
        val time = prefs.githubLastSyncTime.value
        githubLastSyncText.text = if (time > 0L) {
            getString(R.string.webdav_last_sync, DateFormat.getDateTimeInstance().format(Date(time)))
        } else getString(R.string.webdav_last_sync_never)
    }

    private fun DialogGithubSettingsBinding.runAction(action: Action, alert: AlertDialog) {
        val host = requireActivity()
        if (action == Action.CLEAR || (action == Action.SAVE && !githubSyncEnabledSwitch.isChecked)) {
            SyncRouter.configure(host, PROVIDER_GITHUB, enabled = false, autoSync = false)
            if (action == Action.SAVE) {
                dismiss()
                return
            }
            githubSyncEnabledSwitch.isChecked = false
            try {
                prefs.githubToken.save("")
            } catch (_: Exception) {
                githubStatusText.setText(R.string.github_token_unavailable)
                return
            }
            githubTokenInput.text?.clear()
            prefs.githubRepository.save("")
            prefs.githubBranch.save("main")
            prefs.githubLastSyncTime.save(0L)
            prefs.githubSyncFailed.save(false)
            githubRepositoryInput.text?.clear()
            githubBranchInput.setText("main")
            updateTokenHint()
            updateLastSync()
            githubStatusText.setText(R.string.github_token_cleared)
            return
        }
        val repository = githubRepositoryInput.text.toString().trim()
        val branch = githubBranchInput.text.toString().trim()
        if (!GitHubClient.isValidRepository(repository)) {
            githubRepositoryInput.error = getString(R.string.github_invalid_repository)
            githubRepositoryInput.requestFocus()
            githubStatusText.setText(R.string.github_invalid_repository)
            return
        }
        if (!GitHubClient.isValidBranch(branch)) {
            githubBranchInput.error = getString(R.string.github_invalid_branch)
            githubBranchInput.requestFocus()
            githubStatusText.setText(R.string.github_invalid_branch)
            return
        }
        val replacement = githubTokenInput.text.toString().trim()
        val token = replacement.ifEmpty {
            if (prefs.githubRepository.value.isEmpty()) "" else try {
                prefs.githubToken.value
            } catch (_: Exception) {
                githubStatusText.setText(R.string.github_token_unavailable)
                return
            }
        }
        if (token.isBlank()) {
            githubTokenInput.error = getString(R.string.github_missing_token)
            githubTokenInput.requestFocus()
            githubStatusText.setText(R.string.github_missing_token)
            return
        }
        val changed = repository != prefs.githubRepository.value || branch != prefs.githubBranch.value
        val verify = action == Action.TEST || changed || replacement.isNotEmpty() || !prefs.githubSyncEnabled.value
        val save = alert.getButton(DialogInterface.BUTTON_POSITIVE)
        save.isEnabled = false
        updateControls(true)
        operation = lifecycleScope.launch {
            try {
                if (verify) {
                    githubStatusText.setText(R.string.webdav_connecting)
                    val result = V2SyncService.testGitHub(repository, branch, token)
                    if (!alert.isShowing) return@launch
                    if (result is SyncResult.Error) {
                        githubStatusText.text = result.message.replace(token, "…")
                        return@launch
                    }
                    if (action == Action.TEST) {
                        githubStatusText.setText(R.string.sync_connection_success)
                        return@launch
                    }
                }
                val saved = prefs.saveGitHubConfiguration(host, repository, branch, replacement, githubAutoSyncSwitch.isChecked)
                if (!saved) {
                    githubStatusText.setText(R.string.github_token_unavailable)
                    return@launch
                }
                githubTokenInput.text?.clear()
                updateTokenHint()
                updateLastSync()
                if (action == Action.SAVE) {
                    dismiss()
                    return@launch
                }
                githubStatusText.setText(R.string.webdav_syncing)
                val result = V2SyncService.gitHub(host).sync()
                if (prefs.githubRepository.value != repository || prefs.githubBranch.value != branch ||
                    prefs.syncProvider.value != PROVIDER_GITHUB
                ) return@launch
                githubStatusText.text = when (result) {
                    is SyncResult.Error -> getString(R.string.webdav_error, result.message.replace(token, "…"))
                    is SyncResult.Success -> getString(R.string.webdav_success)
                }
                updateLastSync()
            } finally {
                if (alert.isShowing) {
                    save.isEnabled = true
                    updateControls(false)
                }
            }
        }
    }

    companion object {
        const val TAG = "GitHubSettingsDialog"
    }
}
