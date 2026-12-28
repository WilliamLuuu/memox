package cool.hin.memox.presentation.activity.main.fragment.settings

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cool.hin.memox.R
import cool.hin.memox.data.sync.github.GitHubClient
import cool.hin.memox.data.sync.github.GitHubHistory
import cool.hin.memox.databinding.DialogGithubHistoryBinding
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GitHubHistoryDialog() : DialogFragment() {
    private var session: GitHubHistory? = null
    private var operation: Job? = null
    private var previewObserver: Job? = null

    internal constructor(history: GitHubHistory) : this() { session = history }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val host = requireActivity().application
        val builder = MaterialAlertDialogBuilder(requireContext())
        val views = DialogGithubHistoryBinding.inflate(LayoutInflater.from(builder.context))
        val dialog = builder.setTitle(R.string.history_title)
            .setView(views.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.back, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            val browser = Browser(dialog, views)
            browser.load {
                val history = session ?: withContext(Dispatchers.IO) { GitHubHistory(host) }
                val notes = history.notes()
                session = history
                browser.showNotes(notes)
            }
        }
        return dialog
    }

    override fun onDestroyView() {
        operation?.cancel()
        operation = null
        previewObserver?.cancel()
        previewObserver = null
        session = null
        super.onDestroyView()
    }

    private inner class Browser(private val dialog: AlertDialog, private val views: DialogGithubHistoryBinding) {
        private val back = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
        private val displayTime = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        private val gitTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        private var notes = emptyList<GitHubHistory.Note>()
        private val versions = mutableListOf<GitHubHistory.Version>()
        private var nextPage = 1
        private var more = false

        init {
            back.isVisible = false
            views.historySearch.doAfterTextChanged { if (views.historySearch.isVisible) filter() }
            dialog.setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_BACK && back.isVisible && back.isEnabled) {
                    if (event.action == KeyEvent.ACTION_UP) back.performClick()
                    true
                } else false
            }
        }

        fun load(saving: Boolean = false, task: suspend () -> Unit) {
            val host = requireContext().applicationContext
            views.historyProgress.isVisible = true
            views.historyList.isEnabled = false
            views.historyAction.isEnabled = false
            views.historySearch.isEnabled = false
            back.isEnabled = false
            status(if (saving) R.string.history_loading_copy else R.string.history_loading)
            operation = lifecycleScope.launch {
                try {
                    task()
                    if (saving) {
                        Toast.makeText(host, R.string.history_saved, Toast.LENGTH_SHORT).show()
                        dismissAllowingStateLoss()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) return@launch
                    when (e) {
                        is GitHubHistory.TargetChanged, is GitHubHistory.Protected -> blockAccess(e)
                        else -> status(if (saving) R.string.history_copy_error else R.string.history_error)
                    }
                } finally {
                    views.historyProgress.isVisible = false
                    views.historyList.isEnabled = true
                    views.historyAction.isEnabled = true
                    views.historySearch.isEnabled = true
                    back.isEnabled = true
                }
            }
        }

        private fun status(message: Int) {
            views.historyStatus.isVisible = message != 0
            if (message != 0) views.historyStatus.setText(message)
        }

        private fun action(label: Int, click: () -> Unit) {
            views.historyAction.isVisible = true
            views.historyAction.setText(label)
            views.historyAction.setOnClickListener { click() }
        }

        private fun clearPreview() {
            previewObserver?.cancel()
            previewObserver = null
            views.historyPreview.text = null
            views.historyScroll.isVisible = false
            views.historyAction.isVisible = false
            views.historyAction.setOnClickListener(null)
        }

        private fun blockAccess(error: Exception) {
            clearPreview()
            views.historyList.isVisible = false
            views.historyList.adapter = null
            views.historyList.onItemClickListener = null
            views.historySearch.isVisible = false
            versions.clear()
            notes = emptyList()
            back.isVisible = error is GitHubHistory.Protected
            back.setOnClickListener { load { showNotes(checkNotNull(session).notes()) } }
            status(when (error) {
                is GitHubHistory.Protected -> R.string.history_protected
                is GitHubHistory.TargetChanged -> R.string.history_target_changed
                else -> R.string.history_error
            })
        }

        private fun rows(labels: List<String>, onClick: (Int) -> Unit) {
            clearPreview()
            views.historyList.isVisible = labels.isNotEmpty()
            views.historyList.adapter = ArrayAdapter(dialog.context, android.R.layout.simple_list_item_1, labels)
            views.historyList.setOnItemClickListener { _, _, index, _ -> onClick(index) }
        }

        fun showNotes(entries: List<GitHubHistory.Note>) {
            notes = entries
            back.isVisible = false
            views.historySearch.isVisible = true
            filter()
        }

        private fun filter() {
            val query = views.historySearch.text.toString().trim()
            val matches = notes.filter { it.title.contains(query, true) || it.uuid.contains(query, true) }
            status(if (matches.isEmpty()) R.string.history_no_notes else 0)
            rows(matches.map { note ->
                val name = if (note.locked) getString(R.string.history_locked) else note.title.ifBlank { getString(R.string.history_untitled) }
                val title = if (note.deleted) getString(R.string.history_deleted, name) else name
                "${title.lineSequence().first().take(64)}\n${displayTime.format(Date(note.time))} · ${note.uuid.take(8)}"
            }) { index ->
                views.historySearch.clearFocus()
                ViewCompat.getWindowInsetsController(views.root)?.hide(WindowInsetsCompat.Type.ime())
                views.historySearch.isVisible = false
                views.historyList.isVisible = false
                back.isVisible = true
                back.setOnClickListener { showNotes(notes) }
                versions.clear()
                nextPage = 1
                loadVersions(matches[index])
            }
        }

        private fun loadVersions(note: GitHubHistory.Note) {
            load {
                val page = checkNotNull(session).versions(note.uuid, nextPage)
                val offset = versions.size
                versions.addAll(page)
                nextPage++
                more = page.size == GitHubClient.HISTORY_PAGE_SIZE
                showVersions(note, offset)
            }
        }

        private fun showVersions(note: GitHubHistory.Note, position: Int) {
            back.setOnClickListener { showNotes(notes) }
            status(when {
                versions.isEmpty() -> R.string.history_no_versions
                position == versions.size -> R.string.history_end
                else -> 0
            })
            rows(versions.map { version ->
                val time = gitTime.parse(version.date) ?: throw IllegalArgumentException()
                "${displayTime.format(time)} · ${version.sha.take(8)}"
            }) { index ->
                views.historyList.isVisible = false
                views.historyAction.isVisible = false
                back.setOnClickListener { showVersions(note, index) }
                load {
                    val preview = versions[index].preview()
                    if (preview == null) status(R.string.history_removed) else showPreview(note.uuid, preview)
                }
            }
            views.historyList.setSelection(position.coerceAtMost(versions.lastIndex).coerceAtLeast(0))
            if (more) action(R.string.history_more) { loadVersions(note) }
        }

        private fun showPreview(uuid: String, preview: GitHubHistory.Preview) {
            previewObserver = lifecycleScope.launch {
                try {
                    checkNotNull(session).observeSource(uuid)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) return@launch
                    operation?.cancel()
                    blockAccess(e)
                }
            }
            val format = getString(if (preview.markdown) R.string.history_markdown else R.string.history_text)
            views.historyStatus.text = getString(R.string.history_preview_info, format, preview.attachments)
            views.historyScroll.isVisible = true
            views.historyPreview.text = if (preview.title.isBlank()) preview.body else "${preview.title}\n\n${preview.body}"
            views.historyScroll.scrollTo(0, 0)
            action(R.string.history_make_copy) {
                status(R.string.history_warning)
                action(R.string.history_confirm_copy) { load(saving = true) { preview.restore() } }
            }
        }
    }
}
