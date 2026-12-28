package cool.hin.memox.presentation.activity.note

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
import android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.Spanned
import android.text.style.URLSpan
import android.util.Log
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.View.GONE
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams
import android.view.ViewGroup.VISIBLE
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import cool.hin.memox.R
import cool.hin.memox.data.model.FileAttachment
import cool.hin.memox.data.model.Type
import cool.hin.memox.data.model.generateBaseNote
import cool.hin.memox.data.sync.DeferredAttachments
import cool.hin.memox.data.sync.SyncJournal
import cool.hin.memox.data.sync.V2SyncService
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.databinding.ActivityEditBinding
import cool.hin.memox.databinding.DialogInputBinding
import cool.hin.memox.presentation.IMAGE_PLACEHOLDER
import cool.hin.memox.presentation.InlineImageSpan
import cool.hin.memox.presentation.activity.LockedActivity
import cool.hin.memox.presentation.activity.main.MainActivity
import cool.hin.memox.presentation.activity.main.MainActivity.Companion.EXTRA_FRAGMENT_TO_OPEN
import cool.hin.memox.presentation.activity.main.MainActivity.Companion.EXTRA_SKIP_START_VIEW_ON_BACK
import cool.hin.memox.presentation.activity.main.fragment.DisplayLabelFragment.Companion.EXTRA_DISPLAYED_LABEL
import cool.hin.memox.presentation.activity.main.fragment.DisplayFolderFragment.Companion.EXTRA_DISPLAYED_FOLDER
import cool.hin.memox.presentation.activity.note.reminders.RemindersActivity
import cool.hin.memox.presentation.add
import cool.hin.memox.presentation.addIconButton
import cool.hin.memox.presentation.displayEditLabelDialog
import cool.hin.memox.presentation.displayFormattedTimestamp
import cool.hin.memox.presentation.extractColor
import cool.hin.memox.presentation.getQuantityString
import cool.hin.memox.presentation.hideKeyboard
import cool.hin.memox.presentation.isLightColor
import cool.hin.memox.presentation.setCancelButton
import cool.hin.memox.presentation.setControlsContrastColorForAllViews
import cool.hin.memox.presentation.setLightStatusAndNavBar
import cool.hin.memox.presentation.setTextSizeSp
import cool.hin.memox.presentation.setupProgressDialog
import cool.hin.memox.presentation.setupReminderChip
import cool.hin.memox.presentation.showAndFocus
import cool.hin.memox.presentation.showKeyboard
import cool.hin.memox.presentation.view.misc.NotNullLiveData
import cool.hin.memox.presentation.view.note.ErrorAdapter
import cool.hin.memox.presentation.view.note.action.ActionSelectionBottomSheet
import cool.hin.memox.presentation.view.note.action.AddBottomSheet
import cool.hin.memox.presentation.view.note.action.MoreNoteBottomSheet
import cool.hin.memox.presentation.view.note.audio.AudioAdapter
import cool.hin.memox.presentation.view.note.preview.PreviewFileAdapter
import cool.hin.memox.presentation.view.note.preview.PreviewImageAdapter
import cool.hin.memox.presentation.viewmodel.MemoXModel
import cool.hin.memox.presentation.viewmodel.preference.EditAction
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.NotesSortBy
import cool.hin.memox.presentation.viewmodel.preference.displaySmallerSize
import cool.hin.memox.presentation.viewmodel.preference.editBodySize
import cool.hin.memox.presentation.viewmodel.preference.editTitleSize
import cool.hin.memox.presentation.viewmodel.preference.isAutoSortChecked
import cool.hin.memox.presentation.widget.WidgetProvider
import cool.hin.memox.utils.FileError
import cool.hin.memox.utils.changeStatusAndNavigationBarColor
import cool.hin.memox.utils.changehistory.ChangeHistory
import cool.hin.memox.utils.findWebUrls
import cool.hin.memox.utils.getUriForFile
import cool.hin.memox.utils.isInLandscapeMode
import cool.hin.memox.utils.log
import cool.hin.memox.utils.mergeSkipFirst
import cool.hin.memox.utils.observeSkipFirst
import cool.hin.memox.utils.security.showBiometricOrPinPrompt
import cool.hin.memox.utils.textMaxLengthFilter
import cool.hin.memox.utils.wrapWithChooser
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class EditActivity(private val type: Type) : LockedActivity<ActivityEditBinding>() {
    private lateinit var audioAdapter: AudioAdapter
    private lateinit var fileAdapter: PreviewFileAdapter
    protected var search = Search()

    internal val notallyModel: MemoXModel by viewModels()
    protected val actionHandler: NoteActionHandler by lazy { NoteActionHandler(this, notallyModel) }

    internal lateinit var changeHistory: ChangeHistory
    protected var undo: View? = null
    protected var redo: View? = null
    protected var jumpToTop: View? = null
    protected var jumpToBottom: View? = null

    internal var colorInt: Int = -1
    protected var inputMethodManager: InputMethodManager? = null

    private lateinit var noteLockActivityResultLauncher: ActivityResultLauncher<Intent>

    protected val canEdit
        get() = true

    private val autoSaveHandler = Handler(Looper.getMainLooper())

    private var attachmentLoad: Job? = null
    private var attachmentMessage: Snackbar? = null

    private var suppressDraft = false
    private val autoSaveRunnable = Runnable {
        lifecycleScope.launch(Dispatchers.Main) {
            updateModel()
            if (notallyModel.isModified()) {
                Log.d(TAG, "Auto-saving note...")
                saveNote()
            }
        }
    }

    override fun finish() {
        val ask =
            notallyModel.preferences.savePolicy.value ==
                cool.hin.memox.presentation.viewmodel.preference.SavePolicy.ASK_ON_EXIT
        if (ask && !isChangingConfigurations && !notallyModel.isEmpty() && notallyModel.isModified()) {
            showExitSaveDialog()
            return
        }
        closeWithSave()
    }

    private fun closeWithSave() {
        @Suppress("DEPRECATION")
        lifecycleScope.launch(Dispatchers.Main) {
            checkSave()
            suppressDraft = true
            clearDraft()
            if (!isChangingConfigurations) {
                notallyModel.originalNote?.uuid?.takeIf { it.isNotEmpty() }?.let { uuid ->
                    cool.hin.memox.data.security.NoteCrypto.clearSession(application, uuid)
                }
            }
            super.finish()
            // Keep-style close: editor zoom-fades out, the underlying list stays put (no anim).
            overridePendingTransition(0, R.anim.note_zoom_out)
        }
    }

    private fun showExitSaveDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.save_changes_title)
            .setMessage(R.string.save_changes_message)
            .setPositiveButton(R.string.save) { _, _ -> closeWithSave() }
            .setNegativeButton(R.string.discard_changes) { _, _ ->
                lifecycleScope.launch {
                    if (notallyModel.isNewNote) notallyModel.deleteBaseNote()
                    suppressDraft = true
                    clearDraft()
                    notallyModel.originalNote?.uuid?.takeIf { it.isNotEmpty() }?.let {
                        cool.hin.memox.data.security.NoteCrypto.clearSession(application, it)
                    }
                    @Suppress("DEPRECATION") super.finish()
                    overridePendingTransition(0, R.anim.note_zoom_out)
                }
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    protected open suspend fun checkSave() {
        if (notallyModel.isEmpty()) {
            notallyModel.deleteBaseNote()
        } else if (notallyModel.isModified()) {
            saveNote()
        }
    }

    internal open fun updateModel() {
        notallyModel.modifiedTimestamp = System.currentTimeMillis()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("id", notallyModel.id)
        if (notallyModel.isModified()) {
            lifecycleScope.launch { saveNote() }
        }
    }

    open suspend fun saveNote(): Long {
        updateModel()
        return notallyModel.saveNote().also {
            WidgetProvider.sendBroadcast(application, longArrayOf(it))
            SyncRouter.syncNow(application)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        setIntent(intent)
        val selectedId = intent.getLongExtra(EXTRA_SELECTED_BASE_NOTE, -1L)
        if (selectedId != -1L) {
            lifecycleScope.launch {
                checkSave()
                loadNote(selectedId, null, null, false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionHandler.setupActivityResultLaunchers()
        inputMethodManager =
            ContextCompat.getSystemService(baseContext, InputMethodManager::class.java)
        notallyModel.type = type
        initialiseBinding()
        setContentView(binding.root)
        // Open/close is a Keep-style zoom+fade window animation (R.anim.note_zoom_in/out) applied
        // via overridePendingTransition in MemoXFragment (open) and finish() (close). We avoid
        // activity shared-element/content transitions here on purpose: they scale the whole
        // editor including the top and bottom bars, which looked stiff. A window animation scales
        // everything uniformly — elegant, no per-bar distortion.
        configureEdgeToEdgeInsets()

        noteLockActivityResultLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                if (result.resultCode == Activity.RESULT_OK) {
                    unlockNoteContent()
                }
            }

        initChangeHistory()
        lifecycleScope.launch {
            val persistedId = savedInstanceState?.getLong("id")
            val selectedId = intent.getLongExtra(EXTRA_SELECTED_BASE_NOTE, 0L)
            val id = persistedId ?: selectedId
            loadNote(id, persistedId, savedInstanceState, true)
        }
    }

    private suspend fun loadNote(
        id: Long,
        persistedId: Long?,
        savedInstanceState: Bundle?,
        initListeners: Boolean,
    ) {
        attachmentLoad?.cancel()
        attachmentMessage?.dismiss()
        changeHistory.reset()
        if (persistedId == null || notallyModel.originalNote == null) {
            notallyModel.setState(id, intent.data == null)
        }
        if (notallyModel.contentUnavailable) {
            promptRecoveryPassword(id, initListeners)
            return
        }

        restoreDraft()
        if (notallyModel.isNewNote) {
            when (intent.action) {
                Intent.ACTION_SEND,
                Intent.ACTION_SEND_MULTIPLE,
                Intent.ACTION_VIEW -> handleSharedNote()

                else -> {
                    intent.getStringExtra(EXTRA_DISPLAYED_LABEL)?.let {
                        notallyModel.setLabels(listOf(it))
                    }
                    intent.getStringExtra(EXTRA_DISPLAYED_FOLDER)?.let {
                        notallyModel.folderId = it
                    }
                }
            }
        }

        initBottomMenu()
        resetToolbars()
        if (initListeners) setupListeners()
        setStateFromModel(savedInstanceState)

        if (initListeners) configureUI()
        if (notallyModel.locked) {
            showNoteLockScreen()
        } else {
            binding.ScrollView.visibility = VISIBLE
            loadAttachments()
        }
        setupEditNoteReminderChip()
    }

    private fun draftKey(): String =
        notallyModel.originalNote?.uuid?.takeIf { it.isNotEmpty() } ?: "local-${notallyModel.id}"

    private fun restoreDraft() {
        if (!isAskOnExit() || notallyModel.protection.isEncrypted) return
        val draft = cool.hin.memox.data.note.NoteDraftStore.load(this, draftKey()) ?: return
        if (draft.modifiedAt <= notallyModel.modifiedTimestamp) {
            clearDraft()
            return
        }
        notallyModel.title = draft.title
        notallyModel.body = android.text.SpannableStringBuilder(draft.body)
        notallyModel.setLabels(draft.labels)
        notallyModel.images.value = draft.images
        notallyModel.files.value = draft.files
        notallyModel.audios.value = draft.audios
        notallyModel.modifiedTimestamp = draft.modifiedAt
    }

    private fun saveDraft() {
        if (!isAskOnExit() || notallyModel.protection.isEncrypted) return
        if (notallyModel.isEmpty()) return
        cool.hin.memox.data.note.NoteDraftStore.save(
            this,
            draftKey(),
            notallyModel.title,
            notallyModel.body.toString(),
            notallyModel.labels.toList(),
            notallyModel.images.value,
            notallyModel.files.value,
            notallyModel.audios.value,
        )
    }

    private fun clearDraft() {
        cool.hin.memox.data.note.NoteDraftStore.clear(this, draftKey())
    }

    private fun isAskOnExit(): Boolean =
        preferences.savePolicy.value ==
            cool.hin.memox.presentation.viewmodel.preference.SavePolicy.ASK_ON_EXIT

    override fun onPause() {
        if (!suppressDraft) saveDraft()
        super.onPause()
    }
    private fun promptRecoveryPassword(id: Long, initListeners: Boolean) {
        val input =
            android.widget.EditText(this).apply {
                hint = getString(R.string.note_recovery_password_hint)
                inputType =
                    android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine()
            }
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_recovery_password_title)
                .setMessage(R.string.note_recovery_password_required)
                .setView(input)
                .setCancelable(false)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = input.text.toString()
                if (password.isEmpty()) {
                    input.error = getString(R.string.note_recovery_password_empty)
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    val unlocked = notallyModel.unlockWithRecovery(password.toCharArray())
                    if (unlocked) {
                        dialog.dismiss()
                        loadNote(id, null, null, initListeners)
                    } else {
                        input.error = getString(R.string.note_recovery_password_wrong)
                    }
                }
            }
        }
        dialog.show()
    }

    override fun onRestart() {
        super.onRestart()
        lifecycleScope.launch {
            notallyModel.refreshOriginalNote()
            setupEditNoteReminderChip()
        }
    }

    override fun onStart() {
        super.onStart()
        // If launched with an initial search query (from global search), auto-start in-note search
        intent.getStringExtra(EXTRA_INITIAL_SEARCH_QUERY)?.let { initialQuery ->
            if (initialQuery.isNotBlank()) {
                binding.EnterSearchKeyword.postOnAnimation {
                    startSearch()
                    binding.EnterSearchKeyword.setText(initialQuery)
                    binding.EnterSearchKeyword.setSelection(initialQuery.length)
                }
            }
            intent.removeExtra(EXTRA_INITIAL_SEARCH_QUERY)
        }
    }

    private var lastImeBottomInset = 0
    private var lastNavBarBottomInset = 0

    private fun configureEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding.BottomAppBarLayout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateBottomBarSpacing()
        }
        binding.MarkdownToolbarScroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateBottomBarSpacing()
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContentLayout) { view, insets ->
            val systemBarsInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            lastImeBottomInset = imeInsets.bottom
            lastNavBarBottomInset = systemBarsInsets.bottom
            binding.BottomAppBarLayout.visibility =
                if (imeInsets.bottom > 0) GONE else VISIBLE

            view.setPadding(
                systemBarsInsets.left,
                systemBarsInsets.top,
                systemBarsInsets.right,
                systemBarsInsets.bottom + imeInsets.bottom,
            )
            updateBottomBarSpacing()
            insets
        }
    }

    /**
     * Markdown 辅助栏位于 BottomAppBar 上方；BottomAppBar 负责避开系统底部手势区。
     * 键盘弹出时 BottomAppBar 隐藏，辅助栏继续贴着 IME 顶部。
     */
    protected fun updateBottomBarSpacing() {
        val bottomAppBarHeight =
            if (binding.BottomAppBarLayout.isVisible) binding.BottomAppBarLayout.height else 0
        binding.BottomAppBarLayout.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
            bottomMargin = 0
        }
        // 主内容底部已经让出了系统导航栏高度；BottomAppBar 自身也覆盖该区域。
        // 两者都按完整高度叠减会留下一个导航栏高度的空隙，所以这里减掉导航栏 inset。
        val bottomBarOverlap =
            (bottomAppBarHeight - lastNavBarBottomInset).coerceAtLeast(0)
        binding.MarkdownToolbarScroll.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
            bottomMargin = if (lastImeBottomInset > 0) 0 else bottomBarOverlap
        }
        binding.ScrollView.updatePadding(
            bottom = bottomAppBarHeight + lastNavBarBottomInset,
        )
    }

    override fun onDestroy() {
        autoSaveHandler.removeCallbacks(autoSaveRunnable)
        super.onDestroy()
    }

    internal fun resetIdleTimer() {
        autoSaveHandler.removeCallbacks(autoSaveRunnable)
        val askOnExit =
            preferences.savePolicy.value ==
                cool.hin.memox.presentation.viewmodel.preference.SavePolicy.ASK_ON_EXIT
        if (askOnExit) return
        val idleTime = preferences.autoSaveAfterIdleTime.value
        if (idleTime > -1) {
            autoSaveHandler.postDelayed(autoSaveRunnable, idleTime.toLong() * 1000)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_AUDIO_PERMISSION -> {
                if (
                    grantResults.isNotEmpty() &&
                        grantResults[0] == PackageManager.PERMISSION_GRANTED
                ) {
                    actionHandler.startRecordAudioActivity()
                } else handleRejection(R.string.to_record_audio)
            }
            NoteActionHandler.REQUEST_NOTIFICATION_PERMISSION_PIN_TO_STATUS -> {
                if (
                    grantResults.isNotEmpty() &&
                        grantResults[0] == PackageManager.PERMISSION_GRANTED
                ) {
                    notallyModel.isPinnedToStatus = true
                    bindPinned()
                    refreshStatusBarPin(notallyModel.getBaseNote())
                } else handleRejection(R.string.to_pin_note_status_bar)
            }
        }
    }

    protected open fun initChangeHistory() {
        changeHistory =
            ChangeHistory().apply {
                canUndo.observe(this@EditActivity) { canUndo -> undo?.isVisible = canUndo }
                canRedo.observe(this@EditActivity) { canRedo -> redo?.isVisible = canRedo }
                stackPointer.observe(this@EditActivity) { _ -> resetIdleTimer() }
            }
    }

    fun finishAfterDeleteForever() = super.finish()

    private fun showActionSelectionDialog(
        oldAction: EditAction,
        index: Int,
        isBottomBar: Boolean = false,
    ) {
        val actions = EditAction.entries.filter { it != EditAction.RESTORE && it != EditAction.LOCK_NOTE }
        ActionSelectionBottomSheet(
                actions,
                notallyModel,
                oldAction,
                title = getString(R.string.swap_action),
                onReset = {
                    val prefs = MemoXPreferences.getInstance(this)
                    if (isBottomBar) {
                        prefs.editNoteActivityBottomAction.save(
                            MemoXPreferences.DEFAULT_EDIT_NOTE_BOTTOM_ACTION
                        )
                    } else {
                        val currentActions =
                            prefs.getSafeEditNoteActivityTopActions().toMutableList()
                        if (index in currentActions.indices) {
                            currentActions[index] =
                                MemoXPreferences.DEFAULT_EDIT_NOTE_TOP_ACTIONS[index]
                            prefs.editNoteActivityTopActions.save(currentActions)
                        }
                    }
                },
                colorInt,
            ) { newAction ->
                val prefs = MemoXPreferences.getInstance(this)
                if (isBottomBar) {
                    prefs.editNoteActivityBottomAction.save(newAction)
                } else {
                    val currentActions = prefs.getSafeEditNoteActivityTopActions().toMutableList()
                    if (index in currentActions.indices) {
                        currentActions[index] = newAction
                        prefs.editNoteActivityTopActions.save(currentActions)
                    }
                }
            }
            .show(supportFragmentManager, ActionSelectionBottomSheet.TAG)
    }

    protected open fun resetToolbars() {
        binding.Toolbar.setNavigationOnClickListener { finish() }
        updateTopActions(preferences.getSafeEditNoteActivityTopActions())
        updateBottomActions(preferences.editNoteActivityBottomAction.value)
    }

    protected fun updateSearchResults(query: String) {
        val amountBefore = search.results.value
        val amount = highlightSearchResults(query)
        this.search.results.value = amount
        if (amount > 0) {
            search.resultPos.value =
                when {
                    amountBefore < 1 -> 0
                    search.resultPos.value >= amount -> amount - 1
                    else -> search.resultPos.value
                }
        }
    }

    /**
     * Visibly highlights found search results in the UI.
     *
     * @return amount of search results found
     */
    abstract fun highlightSearchResults(search: String): Int

    abstract fun selectSearchResult(resultPos: Int)

    private var navigationIconBeforeSearch: Drawable? = null

    fun startSearch() {
        binding.Toolbar.apply {
            menu.clear()
            search.nextMenuItem =
                menu
                    .add(R.string.previous, R.drawable.arrow_upward) {
                        search.resultPos.apply {
                            if (value > 0) {
                                value -= 1
                            } else {
                                value = search.results.value - 1
                            }
                        }
                    }
                    .setEnabled(false)
            search.prevMenuItem =
                menu
                    .add(R.string.next, R.drawable.arrow_downward) {
                        search.resultPos.apply {
                            if (value < search.results.value - 1) {
                                value += 1
                            } else {
                                value = 0
                            }
                        }
                    }
                    .setEnabled(false)
            setNavigationOnClickListener { endSearch() }
            navigationIconBeforeSearch = navigationIcon
            setNavigationIcon(R.drawable.close)
            setControlsContrastColorForAllViews(colorInt, overwriteBackground = false)
        }
        binding.EnterSearchKeyword.apply {
            visibility = VISIBLE
            requestFocus()
            showKeyboard(this)
        }
        binding.SearchResults.apply {
            text = ""
            visibility = VISIBLE
        }
    }

    protected fun isInSearchMode(): Boolean = binding.EnterSearchKeyword.visibility == VISIBLE

    protected fun updateJumpButtonsVisibility(manualSize: Int? = null) {
        jumpToTop?.post {
            val show =
                (manualSize ?: binding.EnterBody.lineCount) > (if (isInLandscapeMode) 30 else 75)
            jumpToTop?.isVisible = show
            jumpToBottom?.isVisible = show
        }
    }

    protected fun endSearch() {
        binding.EnterSearchKeyword.apply {
            visibility = GONE
            setText("")
        }
        binding.SearchResults.apply {
            visibility = GONE
            text = ""
        }
        resetToolbars()
        binding.Toolbar.navigationIcon = navigationIconBeforeSearch
        binding.Toolbar.setControlsContrastColorForAllViews(colorInt, overwriteBackground = false)
    }

    protected open fun initBottomMenu() {
        binding.BottomAppBarLeft.apply {
            removeAllViews()
            addIconButton(R.string.adding_files, R.drawable.add, colorInt, marginStart = 0) {
                AddBottomSheet(actionHandler, colorInt)
                    .show(supportFragmentManager, AddBottomSheet.TAG)
            }
        }
        binding.BottomAppBarCenter.apply {
            removeAllViews()
            jumpToTop =
                addIconButton(
                    R.string.jump_to_top,
                    R.drawable.vertical_align_top,
                    colorInt,
                    marginStart = 0,
                ) {
                    binding.ScrollView.apply { post { fullScroll(View.FOCUS_UP) } }
                }
            jumpToBottom =
                addIconButton(
                    R.string.jump_to_bottom,
                    R.drawable.vertical_align_bottom,
                    colorInt,
                    marginStart = 2,
                ) {
                    binding.ScrollView.apply {
                        post {
                            val lastChild: View? = binding.ScrollView.getChildAt(0)
                            if (lastChild != null) {
                                val bottom: Int =
                                    lastChild.bottom + binding.ScrollView.paddingBottom
                                binding.ScrollView.smoothScrollTo(0, bottom)
                            } else {
                                fullScroll(View.FOCUS_DOWN)
                            }
                        }
                    }
                }
            updateJumpButtonsVisibility()
        }
        updateBottomActions(preferences.editNoteActivityBottomAction.value)
        setBottomAppBarColor(colorInt)
    }

    protected open fun openMoreOptionsBottomSheet() {
        val prefs = MemoXPreferences.getInstance(this@EditActivity)
        val topActions = prefs.getSafeEditNoteActivityTopActions()

        // bottomAction 传 null：不在三点菜单里排除任何动作，导出/置顶等一律收在三点菜单内。
        MoreNoteBottomSheet(notallyModel, colorInt, actionHandler, topActions, bottomAction = null)
            .show(supportFragmentManager, MoreNoteBottomSheet.TAG)
    }

    private fun updateBottomActions(bottomAction: EditAction) {
        binding.BottomAppBarRight.apply {
            removeAllViews()

            // 底部栏只保留 撤销/重做 + 三点菜单；导出/置顶等所有其它动作一律收在三点菜单内，
            // 不再在底部栏渲染任何可配置快捷动作按钮（bottomAction 仅保留供旧偏好读取，不再渲染）。

            // 撤销/重做：Keep 风格，无可撤销/重做内容时隐藏，位于三点菜单左侧
            undo =
                addIconButton(
                        R.string.undo,
                        R.drawable.undo,
                        colorInt,
                        marginStart = 2,
                        onLongClick = {
                            try {
                                changeHistory.undoAll()
                            } catch (e: ChangeHistory.ChangeHistoryException) {
                                application.log(TAG, throwable = e)
                            }
                            true
                        },
                    ) {
                        try {
                            changeHistory.undo()
                        } catch (e: ChangeHistory.ChangeHistoryException) {
                            application.log(TAG, throwable = e)
                        }
                    }
                    .apply { isVisible = changeHistory.canUndo.value }
            redo =
                addIconButton(
                        R.string.redo,
                        R.drawable.redo,
                        colorInt,
                        marginStart = 2,
                        onLongClick = {
                            try {
                                changeHistory.redoAll()
                            } catch (e: ChangeHistory.ChangeHistoryException) {
                                application.log(TAG, throwable = e)
                            }
                            true
                        },
                    ) {
                        try {
                            changeHistory.redo()
                        } catch (e: ChangeHistory.ChangeHistoryException) {
                            application.log(TAG, throwable = e)
                        }
                    }
                    .apply { isVisible = changeHistory.canRedo.value }

            addIconButton(
                R.string.tap_for_more_options,
                R.drawable.more_vert,
                colorInt,
                marginStart = 0,
            ) {
                openMoreOptionsBottomSheet()
            }
        }
    }

    fun ViewGroup.addBottomAction(action: EditAction) {
        val (title, icon) =
            action.getTitleAndIcon(
                notallyModel.pinned,
                notallyModel.folder,
                notallyModel.type,
                notallyModel.isPinnedToStatus,
                notallyModel.locked,
            )
        val button = addIconButton(title, icon, colorInt) { actionHandler.handleAction(action) }

        // Try to get the view for long click
        post {
            button.setOnLongClickListener {
                showActionSelectionDialog(action, index = 0, isBottomBar = true)
                true
            }
        }
    }

    abstract fun configureUI()

    open fun setupListeners() {
        binding.EnterTitle.initHistory(changeHistory) { text ->
            notallyModel.title = text.trim().toString()
        }
        val textMaxLengthFilter = application.textMaxLengthFilter()
        binding.EnterTitle.filters = textMaxLengthFilter
        binding.EnterBody.filters = textMaxLengthFilter
        if (canEdit) binding.setupBodySpace()

        search.results.mergeSkipFirst(search.resultPos).observe(this) { (amount, pos) ->
            val hasResults = amount > 0
            binding.SearchResults.text = if (hasResults) "${pos + 1}/$amount" else "0"
            search.nextMenuItem?.isEnabled = hasResults
            search.prevMenuItem?.isEnabled = hasResults
        }

        search.resultPos.observeSkipFirst(this) { pos -> selectSearchResult(pos) }

        binding.EnterSearchKeyword.apply {
            doAfterTextChanged { text ->
                this@EditActivity.search.query = text.toString()
                updateSearchResults(this@EditActivity.search.query)
            }
        }
        setupAdditionalListeners()
    }

    protected open fun setupAdditionalListeners() {
        preferences.editNoteActivityTopActions.observe(this) { topActions ->
            updateTopActions(topActions)
        }
        preferences.editNoteActivityBottomAction.observe(this) { bottomAction ->
            updateBottomActions(bottomAction)
        }
    }

    open fun setStateFromModel(savedInstanceState: Bundle?) {
        val (date, datePrefixResId) =
            when (preferences.notesSorting.value.sortedBy) {
                NotesSortBy.CREATION_DATE -> Pair(notallyModel.timestamp, R.string.creation_date)
                NotesSortBy.MODIFIED_DATE ->
                    Pair(notallyModel.modifiedTimestamp, R.string.modified_date)
                else -> Pair(null, null)
            }
        binding.Date.apply {
            displayFormattedTimestamp(
                date,
                preferences.dateFormat.value,
                preferences.timeFormat.value,
                datePrefixResId,
            )
            setTextSizeSp(notallyModel.textSize.displaySmallerSize)
        }
        binding.EnterTitle.setText(notallyModel.title)
        bindLabels()
        bindFolder()
        setColor()
    }

    internal fun bindLabels() {
        if (notallyModel.labels.isEmpty()) {
            binding.LabelsText.text = getString(R.string.add_label)
            binding.LabelsText.visibility = VISIBLE
            binding.LabelsText.setOnClickListener { promptAddLabel() }
            binding.LabelsText.setOnLongClickListener(null)
        } else {
            binding.LabelsText.text = notallyModel.labels.joinToString(" ") { "#$it" }
            binding.LabelsText.visibility = VISIBLE
            binding.LabelsText.setOnClickListener {
                val first = notallyModel.labels.first()
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        putExtra(EXTRA_FRAGMENT_TO_OPEN, R.id.DisplayLabel)
                        putExtra(EXTRA_DISPLAYED_LABEL, first)
                        putExtra(EXTRA_SKIP_START_VIEW_ON_BACK, true)
                    }
                )
            }
            binding.LabelsText.setOnLongClickListener {
                displayEditLabelDialog(notallyModel.labels.first(), baseModel) { oldLabel, newLabel ->
                    notallyModel.labels.apply {
                        remove(oldLabel)
                        add(newLabel)
                    }
                    bindLabels()
                }
                true
            }
        }
    }

    private fun promptAddLabel() {
        showNoteLabelDialog { value ->
            baseModel.insertLabel(value) {
                if (!notallyModel.labels.contains(value)) notallyModel.labels.add(value)
                bindLabels()
            }
        }
    }

    internal fun bindFolder() {
        val folderId = notallyModel.folderId
        binding.FolderChip.visibility = if (folderId.isEmpty()) GONE else VISIBLE
        binding.FolderName.text = folderId
        binding.FolderChip.setOnClickListener { actionHandler.changeFolder() }
    }

    private fun handleSharedNote() {
        val baseNote = intent.generateBaseNote(this)
        notallyModel.apply {
            body =
                Editable.Factory.getInstance().newEditable(baseNote.text).apply {
                    findWebUrls().forEach { (urlStart, urlEnd) ->
                        setSpan(
                            URLSpan(baseNote.text.substring(urlStart, urlEnd)),
                            urlStart,
                            urlEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
            title = baseNote.title
            addImages(baseNote.images.map { Uri.parse(it.originalName) }.toTypedArray())
            addFiles(baseNote.files.map { Uri.parse(it.originalName) }.toTypedArray())
        }
    }

    /**
     * Imports the picked image [uris] and inserts them inline into the note body at the current
     * cursor position (or at the end if the body has no selection). Each image is represented by an
     * [IMAGE_PLACEHOLDER] with an [cool.hin.memox.presentation.InlineImageSpan]; the
     * resulting text change goes through the change history (undoable) and triggers
     * [MemoXModel.syncImagesFromBody] to keep the `images` list in sync.
     */
    fun insertImagesInline(uris: Array<Uri>) {
        notallyModel.importImages(uris) { attachments ->
            if (attachments.isEmpty()) {
                return@importImages
            }
            lifecycleScope.launch {
                val startPos =
                    binding.EnterBody.selectionStart.takeIf { it >= 0 }
                        ?: binding.EnterBody.length()
                val spans =
                    withContext(Dispatchers.IO) {
                        attachments.mapNotNull { notallyModel.loadInlineImageSpan(it) }
                    }
                if (spans.isEmpty()) {
                    return@launch
                }
                binding.EnterBody.changeTextWithHistory { text ->
                    var pos = startPos.coerceIn(0, text.length)
                    spans.forEach { span ->
                        text.insert(pos, IMAGE_PLACEHOLDER.toString())
                        text.setSpan(span, pos, pos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        pos += 1
                    }
                }
            }
        }
    }

    /**
     * Removes the inline image placeholders (and their [InlineImageSpan]s) whose attachment matches
     * one of [attachments] from the note body. The change goes through the change history
     * (undoable) and triggers [MemoXModel.syncImagesFromBody] so the `images` list and database
     * stay in sync. Used when an image is deleted from the full-screen viewer for NOTE-type notes.
     * The actual image files are cleaned up later by the missing-attachments worker (so undo can
     * re-attach).
     */
    fun deleteInlineImages(attachments: List<FileAttachment>) {
        if (attachments.isEmpty()) {
            return
        }
        val localNames = attachments.map { it.localName }.toSet()
        binding.EnterBody.changeTextWithHistory { text ->
            // Collect placeholder indices to remove, then delete from the end so earlier indices
            // stay valid.
            val toRemove = ArrayList<Int>()
            for (i in 0 until text.length) {
                if (text[i] == IMAGE_PLACEHOLDER) {
                    val span = text.getSpans(i, i + 1, InlineImageSpan::class.java).firstOrNull()
                    if (span != null && span.attachment.localName in localNames) {
                        toRemove.add(i)
                    }
                }
            }
            for (idx in toRemove.asReversed()) {
                text.getSpans(idx, idx + 1, InlineImageSpan::class.java).forEach {
                    text.removeSpan(it)
                }
                text.delete(idx, idx + 1)
            }
        }
    }

    /** Never rebind the body or reset the selection after an asynchronous transfer. */
    private fun loadAttachments(): Boolean {
        val uuid = notallyModel.originalNote?.uuid ?: return false
        if (!DeferredAttachments.pending(application, uuid)) return false
        if (attachmentLoad?.isActive == true) return true
        attachmentMessage?.dismiss()
        val progress = Snackbar.make(binding.root, R.string.sync_download_attachments, Snackbar.LENGTH_INDEFINITE)
            .setAnchorView(binding.BottomAppBarLayout)
        attachmentMessage = progress
        progress.show()
        attachmentLoad = lifecycleScope.launch {
            try {
                val service = V2SyncService(application, SyncJournal.active(application))
                val loaded = service.fetchAttachments(uuid)
                if (isFinishing || notallyModel.originalNote?.uuid != uuid) return@launch
                if (!loaded) {
                    attachmentMessage = Snackbar.make(binding.root, R.string.sync_pending_attachments, Snackbar.LENGTH_INDEFINITE)
                        .setAnchorView(binding.BottomAppBarLayout)
                        .setAction(R.string.sync_retry_attachments) { loadAttachments() }
                        .also { it.show() }
                    return@launch
                }
                binding.ImagePreview.adapter?.notifyDataSetChanged()
                fileAdapter.notifyDataSetChanged()
                audioAdapter.notifyDataSetChanged()
                val images = notallyModel.images.value
                if (images.isNotEmpty() && notallyModel.type == Type.NOTE) {
                    val spans = withContext(Dispatchers.IO) { images.map { notallyModel.loadInlineImageSpan(it) } }
                    if (notallyModel.originalNote?.uuid == uuid && images == notallyModel.images.value) {
                        binding.EnterBody.editableText.attachDownloadedImages(spans)
                    }
                }
            } finally {
                progress.dismiss()
            }
        }
        return true
    }

    private fun setupImages() {
        val imageAdapter =
            PreviewImageAdapter(notallyModel.imageRoot) { position ->
                if (loadAttachments()) return@PreviewImageAdapter
                val intent =
                    Intent(this, ViewImageActivity::class.java).apply {
                        putExtra(ViewImageActivity.EXTRA_POSITION, position)
                        putExtra(EXTRA_SELECTED_BASE_NOTE, notallyModel.id)
                    }
                actionHandler.viewImagesActivityResultLauncher.launch(intent)
            }

        imageAdapter.registerAdapterDataObserver(
            object : RecyclerView.AdapterDataObserver() {

                override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                    binding.ImagePreview.scrollToPosition(positionStart)
                    binding.ImagePreviewPosition.text =
                        "${positionStart + 1}/${imageAdapter.itemCount}"
                }
            }
        )
        binding.ImagePreview.apply {
            setHasFixedSize(true)
            adapter = imageAdapter
            layoutManager = LinearLayoutManager(this@EditActivity, RecyclerView.HORIZONTAL, false)

            val pagerSnapHelper = PagerSnapHelper()
            pagerSnapHelper.attachToRecyclerView(this)
            addOnScrollListener(
                object : RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                        super.onScrollStateChanged(recyclerView, newState)
                        if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                            val snappedView = pagerSnapHelper.findSnapView(layoutManager)
                            if (snappedView != null) {
                                val position = recyclerView.getChildAdapterPosition(snappedView)
                                binding.ImagePreviewPosition.text =
                                    "${position + 1}/${imageAdapter.itemCount}"
                            }
                        }
                    }
                }
            )
        }

        notallyModel.images.observe(this) { list ->
            imageAdapter.submitList(list)
            binding.ImagePreview.isVisible = list.isNotEmpty()
            binding.ImagePreviewPosition.isVisible = list.size > 1
        }
    }

    private fun setupFiles() {
        fileAdapter =
            PreviewFileAdapter({ fileAttachment ->
                if (loadAttachments() || notallyModel.filesRoot == null) {
                    return@PreviewFileAdapter
                }
                val intent =
                    Intent(Intent.ACTION_VIEW)
                        .apply {
                            val file = File(notallyModel.filesRoot, fileAttachment.localName)
                            val uri = this@EditActivity.getUriForFile(file)
                            setDataAndType(uri, fileAttachment.mimeType)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        .wrapWithChooser(this@EditActivity)
                startActivity(intent)
            }) { fileAttachment ->
                MaterialAlertDialogBuilder(this)
                    .setMessage(getString(R.string.delete_file, fileAttachment.originalName))
                    .setCancelButton()
                    .setPositiveButton(R.string.delete) { _, _ ->
                        notallyModel.deleteFiles(arrayListOf(fileAttachment))
                    }
                    .show()
                return@PreviewFileAdapter true
            }

        binding.FilesPreview.apply {
            setHasFixedSize(true)
            adapter = fileAdapter
            layoutManager =
                LinearLayoutManager(this@EditActivity, LinearLayoutManager.HORIZONTAL, false)
        }
        notallyModel.files.observe(this) { list ->
            fileAdapter.submitList(list)
            val visible = list.isNotEmpty()
            binding.FilesPreview.apply {
                isVisible = visible
                if (visible) {
                    post {
                        scrollToPosition(fileAdapter.itemCount)
                        requestLayout()
                    }
                }
            }
        }
    }

    private fun displayFileErrors(errors: List<FileError>) {
        val recyclerView =
            RecyclerView(this).apply {
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                adapter = ErrorAdapter(errors)
                layoutManager = LinearLayoutManager(this@EditActivity)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    scrollIndicators = View.SCROLL_INDICATOR_TOP or View.SCROLL_INDICATOR_BOTTOM
                }
            }

        val message =
            if (errors.isNotEmpty() && errors[0].fileType == MemoXModel.FileType.IMAGE) {
                R.plurals.cant_add_images
            } else {
                R.plurals.cant_add_files
            }
        val title = getQuantityString(message, errors.size)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(recyclerView)
            .setCancelButton()
            .setCancelable(false)
            .show()
    }

    private fun setupAudios() {
        audioAdapter = AudioAdapter { position: Int ->
            if (position != -1 && !loadAttachments()) {
                val audio = notallyModel.audios.value[position]
                val intent = Intent(this, PlayAudioActivity::class.java)
                intent.putExtra(PlayAudioActivity.EXTRA_AUDIO, audio)
                actionHandler.playAudioActivityResultLauncher.launch(intent)
            }
        }
        binding.AudioRecyclerView.adapter = audioAdapter

        notallyModel.audios.observe(this) { list ->
            audioAdapter.submitList(list)
            binding.AudioRecyclerView.isVisible = list.isNotEmpty()
        }
    }

    open fun setColor() {
        colorInt = extractColor(notallyModel.color)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            changeStatusAndNavigationBarColor(colorInt)
            window.setLightStatusAndNavBar(colorInt.isLightColor())
        }
        binding.apply {
            ScrollView.apply {
                setBackgroundColor(colorInt)
                setControlsContrastColorForAllViews(colorInt)
            }
            root.setBackgroundColor(colorInt)
            MainListView.setBackgroundColor(colorInt)
            CheckedListView.setBackgroundColor(colorInt)
            EditNoteReminderChip.setControlsContrastColorForAllViews(colorInt)
        }
        setTopActionBarColor(colorInt)
        setBottomAppBarColor(colorInt)
        if (::fileAdapter.isInitialized) fileAdapter.setColor(colorInt)
        if (::audioAdapter.isInitialized) audioAdapter.setColor(colorInt)
    }

    protected fun setTopActionBarColor(@ColorInt color: Int) {
        binding.Toolbar.apply {
            backgroundTintList = ColorStateList.valueOf(color)
            setControlsContrastColorForAllViews(color)
        }
    }

    protected fun setBottomAppBarColor(@ColorInt color: Int) {
        binding.apply {
            BottomAppBar.setBackgroundColor(color)
            BottomAppBar.setControlsContrastColorForAllViews(color)
            BottomAppBarLayout.backgroundTint = ColorStateList.valueOf(color)
        }
    }

    private fun initialiseBinding() {
        binding = ActivityEditBinding.inflate(layoutInflater)
        binding.AddItem.visibility = GONE
        binding.MainListView.visibility = GONE
        binding.CheckedListView.visibility = GONE

        binding.EnterTitle.setTextSizeSp(notallyModel.textSize.editTitleSize)
        binding.Date.setTextSizeSp(notallyModel.textSize.displaySmallerSize)
        binding.EnterBody.setTextSizeSp(notallyModel.textSize.editBodySize)

        setupImages()
        setupFiles()
        setupAudios()
        notallyModel.addingFiles.setupProgressDialog(this)
        notallyModel.eventBus.observe(this) { event ->
            event.handle { errors -> displayFileErrors(errors) }
        }

        binding.root.isSaveFromParentEnabled = false
    }

    fun bindPinned() {
        updateTopActions(preferences.editNoteActivityTopActions.value)
        updateBottomActions(preferences.editNoteActivityBottomAction.value)
    }

    protected open fun updateTopActions(topActions: List<EditAction>, changeable: Boolean = true) {
        binding.Toolbar.menu.apply {
            clear()
            topActions.forEachIndexed { idx, action ->
                val (title, icon) =
                    action.getTitleAndIcon(
                        notallyModel.pinned,
                        notallyModel.folder,
                        notallyModel.type,
                        notallyModel.isPinnedToStatus,
                        notallyModel.locked,
                    )
                add(title, icon, MenuItem.SHOW_AS_ACTION_ALWAYS, itemId = idx) {
                    actionHandler.handleAction(action)
                }
                // Try to get the view for long click
                if (changeable) {
                    binding.Toolbar.post {
                        findViewById<View>(idx)?.setOnLongClickListener {
                            showActionSelectionDialog(action, idx)
                            true
                        }
                    }
                }
            }
        }
        setTopActionBarColor(colorInt)
    }

    fun setupEditNoteReminderChip() {
        notallyModel.originalNote?.let { note ->
            binding.EditNoteReminderChip.setupReminderChip(
                note,
                preferences.dateFormat.value,
                preferences.timeFormat.value,
                notallyModel.textSize.displaySmallerSize,
            )
            binding.EditNoteReminderChip.setOnClickListener {
                val intent =
                    Intent(this@EditActivity, RemindersActivity::class.java)
                        .putExtra(RemindersActivity.NOTE_ID, note.id)
                startActivity(intent)
            }
        }
    }

    private fun showNoteLockScreen() {
        binding.ScrollView.visibility = GONE
        showBiometricOrPinPrompt(
            false,
            null,
            noteLockActivityResultLauncher,
            R.string.unlock,
            R.string.note_locked,
            onSuccess = { _ -> unlockNoteContent() },
        ) { errorCode ->
            when (errorCode) {
                BIOMETRIC_ERROR_NO_BIOMETRICS -> {
                    MaterialAlertDialogBuilder(this)
                        .setMessage(R.string.unlock_with_biometrics_not_setup)
                        .setPositiveButton(R.string.disable) { _, _ ->
                            lifecycleScope.launch {
                                notallyModel.locked = false
                                unlockNoteContent()
                            }
                        }
                        .setNegativeButton(R.string.tap_to_set_up) { _, _ ->
                            val intent =
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    Intent(Settings.ACTION_BIOMETRIC_ENROLL)
                                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    Intent(Settings.ACTION_FINGERPRINT_ENROLL)
                                } else {
                                    Intent(Settings.ACTION_SECURITY_SETTINGS)
                                }
                            startActivity(intent)
                        }
                        .show()
                }
                BIOMETRIC_ERROR_HW_NOT_PRESENT -> {
                    notallyModel.locked = false
                    unlockNoteContent()
                }
                else -> finish()
            }
        }
    }

    private fun unlockNoteContent() {
        cool.hin.memox.data.security.SecuritySession.onAuthenticated()
        binding.ScrollView.visibility = VISIBLE
        loadAttachments()
    }

    data class Search(
        var query: String = "",
        var prevMenuItem: MenuItem? = null,
        var nextMenuItem: MenuItem? = null,
        var resultPos: NotNullLiveData<Int> = NotNullLiveData(-1),
        var results: NotNullLiveData<Int> = NotNullLiveData(-1),
    )

    companion object {
        private const val TAG = "EditActivity"
        const val REQUEST_AUDIO_PERMISSION = 36

        const val EXTRA_SELECTED_BASE_NOTE = "memox.intent.extra.SELECTED_BASE_NOTE"
        const val EXTRA_SELECTED_LABELS = "memox.intent.extra.SELECTED_LABELS"
        const val EXTRA_NOTE_ID = "memox.intent.extra.NOTE_ID"
        const val EXTRA_FOLDER_FROM = "memox.intent.extra.FOLDER_FROM"
        const val EXTRA_FOLDER_TO = "memox.intent.extra.FOLDER_TO"
        const val EXTRA_INITIAL_SEARCH_QUERY = "memox.intent.extra.INITIAL_SEARCH_QUERY"
    }
}

internal fun Editable.attachDownloadedImages(spans: List<InlineImageSpan?>) {
    var index = 0
    for (position in indices) {
        if (this[position] != IMAGE_PLACEHOLDER) continue
        val span = spans.getOrNull(index++) ?: continue
        if (getSpans(position, position + 1, InlineImageSpan::class.java).isEmpty()) {
            setSpan(span, position, position + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

internal fun ActivityEditBinding.setupBodySpace() {
    val body = EnterBody
    val focusEnd = View.OnClickListener {
        if (body.requestFocus()) {
            body.setSelection(body.length())
            body.context.showKeyboard(body)
        }
    }
    ContentLayout.setOnClickListener(focusEnd)
    BodyEndSpace.setOnClickListener(focusEnd)
    BodyEndSpace.setOnCreateContextMenuListener { menu, _, _ ->
        val clipboard = ContextCompat.getSystemService(body.context, ClipboardManager::class.java)
        if (body.isEnabled && body.keyListener != null && clipboard?.hasPrimaryClip() == true) {
            menu.add(Menu.NONE, android.R.id.paste, Menu.NONE, android.R.string.paste)
                .setOnMenuItemClickListener { item ->
                    if (!body.requestFocus()) return@setOnMenuItemClickListener false
                    body.setSelection(body.length())
                    body.onTextContextMenuItem(item.itemId)
                }
        }
    }
}

internal fun Activity.showNoteLabelDialog(onSave: (String) -> Unit): androidx.appcompat.app.AlertDialog {
    val binding = DialogInputBinding.inflate(layoutInflater)
    val input = binding.EditText
    input.setSingleLine()
    input.imeOptions = EditorInfo.IME_ACTION_DONE
    val dialog =
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_label)
            .setView(binding.root)
            .setCancelButton()
            .setPositiveButton(R.string.save, null)
            .showAndFocus(input)
    val save = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
    save.isEnabled = false
    input.doAfterTextChanged { save.isEnabled = !it.isNullOrBlank() }
    // The default AlertDialog button posts its callback, leaving time for a second IME action.
    save.setOnClickListener {
        if (!dialog.isShowing || !save.isEnabled) return@setOnClickListener
        val value = input.text.toString().trim()
        dialog.dismiss()
        onSave(value)
    }
    input.setOnEditorActionListener { _, action, event ->
        val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER || event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (action != EditorInfo.IME_ACTION_DONE && !enter) return@setOnEditorActionListener false
        if (event == null || event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            save.performClick()
        }
        true
    }
    return dialog
}
