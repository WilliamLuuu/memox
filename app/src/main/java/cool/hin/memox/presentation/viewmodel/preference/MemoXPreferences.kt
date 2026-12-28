package cool.hin.memox.presentation.viewmodel.preference

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cool.hin.memox.R
import cool.hin.memox.data.model.BaseNote
import cool.hin.memox.data.model.Type
import cool.hin.memox.data.sync.SyncAlarmScheduler
import cool.hin.memox.data.sync.SyncJournal
import cool.hin.memox.presentation.viewmodel.preference.Constants.PASSWORD_EMPTY
import cool.hin.memox.utils.backup.importPreferences
import cool.hin.memox.utils.toCamelCase
import org.json.JSONArray
import org.json.JSONObject

class MemoXPreferences private constructor(private val context: Context) {

    private val preferences = PreferenceManager.getDefaultSharedPreferences(context)

    private val encryptedPreferences by lazy {
        EncryptedSharedPreferences.create(
            context,
            "secret_shared_prefs",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    val theme = createEnumPreference(preferences, "theme", Theme.FOLLOW_SYSTEM, R.string.theme)
    val themeColor =
        createEnumPreference(preferences, "themeColor", ThemeColor.DEFAULT, R.string.theme_color)
    val useDynamicColors = BooleanPreference("useDynamicColors", preferences, false)

    val savePolicy =
        createEnumPreference(preferences, "savePolicy", SavePolicy.AUTO, R.string.save_policy)

    val agentApiEnabled =
        BooleanPreference("agentApiEnabled", preferences, false, R.string.agent_api_title)
    val agentApiHost =
        StringPreference(
            "agentApiHost",
            preferences,
            "127.0.0.1",
            R.string.agent_api_host,
        )
    // Lazy on purpose: touching EncryptedSharedPreferences is expensive and must not happen
    // unless the Agent API is actually used.
    val agentApiToken by lazy {
        StringPreference("agentApiToken", encryptedPreferences, "", R.string.agent_api_token)
    }
    val markdownLivePreview =
        BooleanPreference("markdownLivePreview", preferences, true, R.string.markdown_live_preview)
    val markdownInList =
        BooleanPreference("markdownInList", preferences, false, R.string.markdown_in_list)
    /** 新建笔记默认使用 Markdown 源码还是富文本编辑器。 */
    val markdownByDefault =
        BooleanPreference("markdownByDefault", preferences, false, R.string.markdown_default_format)
    /** 链接是否以卡片形式展示（关闭则仅保留可点击的纯文本链接）。 */
    val linkCardEnabled =
        BooleanPreference("linkCardEnabled", preferences, true, R.string.link_card_title)
    /**
     * 插入图片时，超过 1MB 的图片是否自动压缩（感知无损，格式按内容自动选择，见
     * `cool.hin.memox.utils.ImageCompressor`）。仅影响新插入的图片，存量图片不受影响。
     */
    val compressImagesOnInsert =
        BooleanPreference(
            "compressImagesOnInsert",
            preferences,
            true,
            R.string.compress_images_title,
        )
    /**
     * 是否对**已有**笔记图片做一次批量压缩（见 `cool.hin.memox.utils.ImageCompressor` 与
     * `cool.hin.memox.presentation.viewmodel.BaseNoteModel.compressExistingImages`）。
     * 这是一个一次性动作：在设置里把它从「否」拨到「是」会触发一次全量压缩（带确认弹窗），
     * 压缩完成后保持为「是」不影响日常；之后新插入的图片仍只受 [compressImagesOnInsert] 控制。
     */
    val compressExistingImages =
        BooleanPreference(
            "compressExistingImages",
            preferences,
            false,
            R.string.compress_existing_images_title,
        )
    val textSizeNoteEditor =
        FloatPreference(
            "textSizeNoteEditor",
            preferences,
            16f,
            12f,
            32f,
            R.string.text_size_note_editor,
        )
    val textSizeOverview =
        FloatPreference("textSizeOverview", preferences, 16f, 12f, 32f, R.string.text_size_overview)
    val dateFormat =
        createEnumPreference(
            preferences,
            "dateFormat",
            DateFormat.SHORT_ISO,
            R.string.date_format,
        )
    val timeFormat =
        createEnumPreference(
            preferences,
            "timeFormat",
            TimeFormat.TWENTY_FOUR_H,
            R.string.time_format,
        )

    val notesView = createEnumPreference(preferences, "view", NotesView.LIST, R.string.view)
    val notesSorting = NotesSortPreference(preferences)
    val startView =
        StringPreference("startView", preferences, START_VIEW_DEFAULT, R.string.start_view)
    val listItemSorting =
        createEnumPreference(
            preferences,
            "listItemSorting",
            ListItemSort.AUTO_SORT_BY_CHECKED,
            R.string.list_item_auto_sort,
        )

    val labelsHidden = StringSetPreference("labelsHiddenInNavigation", preferences, setOf())
    // Snapshot of `labelsHidden` as of the last successful sync. Used as the merge base so that
    // un-hiding a label on one device can propagate to others (a plain union merge would keep a
    // label hidden forever once any device had hidden it).
    val labelsHiddenLastSynced = StringSetPreference("labelsHiddenLastSynced", preferences, setOf())
    // Folders are local-only (the folder catalog is never synced across devices; only each note's
    // folderId travels inside the note JSON). So the hidden set needs no last-synced merge base.
    val foldersHidden = StringSetPreference("foldersHiddenInNavigation", preferences, setOf())
    val labelTagsHiddenInOverview =
        BooleanPreference(
            "labelsHiddenInOverview",
            preferences,
            false,
            R.string.labels_hidden_in_overview_title,
        )
    val maxLabels =
        IntPreference(
            "maxLabelsInNavigation",
            preferences,
            5,
            0,
            200,
            R.string.max_labels_to_display,
        )

    val autoRemoveDeletedNotesAfterDays =
        IntPreference(
            "autoRemoveDeletedNotesAfterDays",
            preferences,
            0,
            0,
            3650,
            R.string.auto_remove_deleted_notes,
        )

    val backupPassword by lazy {
        StringPreference(
            "backupPassword",
            encryptedPreferences,
            PASSWORD_EMPTY,
            R.string.backup_password,
        )
    }

    // WebDAV sync preferences
    val webdavUrl =
        StringPreference("webdav_url", preferences, "", R.string.webdav_url)
    val webdavUsername =
        StringPreference("webdav_username", preferences, "", R.string.webdav_username)
    val webdavPassword by lazy {
        StringPreference(
            "webdav_password",
            encryptedPreferences,
            "",
            R.string.webdav_password,
        )
    }
    val webdavSyncEnabled =
        BooleanPreference("webdav_sync_enabled", preferences, false, R.string.webdav_sync_enabled)
    val webdavAutoSync =
        BooleanPreference("webdav_auto_sync", preferences, false, R.string.webdav_auto_sync)
    val webdavLastSyncTime =
        LongPreference("webdav_last_sync_time", preferences, 0L)
    val webdavDeletedNoteIds =
        StringSetPreference("webdav_deleted_note_ids", preferences, setOf())
    /** 远端 note.json 指纹缓存（JSON），用于跳过未变更笔记的下载。见 SyncMetaCache。 */
    val webdavNoteMetaCache =
        StringPreference("webdav_note_meta_cache", preferences, "")

    val githubRepository = StringPreference("github_repository", preferences, "")
    val githubBranch = StringPreference("github_branch", preferences, "main")
    val githubToken by lazy { StringPreference("github_token", encryptedPreferences, "") }
    val githubSyncEnabled = BooleanPreference("github_sync_enabled", preferences, false)
    val githubAutoSync = BooleanPreference("github_auto_sync", preferences, false)
    val githubLastSyncTime = LongPreference("github_last_sync_time", preferences, 0L)
    val githubSyncFailed = BooleanPreference("github_sync_failed", preferences, false)
    val syncProvider =
        StringPreference("sync_provider", preferences, PROVIDER_NONE)

    // OneDrive sync preferences
    val onedriveAccessToken by lazy {
        StringPreference("onedrive_access_token", encryptedPreferences, "")
    }
    val onedriveRefreshToken by lazy {
        StringPreference("onedrive_refresh_token", encryptedPreferences, "")
    }
    val onedriveTokenExpiresAt =
        LongPreference("onedrive_token_expires_at", preferences, 0L)
    val onedriveAccount =
        StringPreference("onedrive_account", preferences, "")
    val onedriveSyncEnabled =
        BooleanPreference("onedrive_sync_enabled", preferences, false, R.string.onedrive_sync_enabled)
    val onedriveAutoSync =
        BooleanPreference("onedrive_auto_sync", preferences, false, R.string.onedrive_auto_sync)
    val onedriveLastSyncTime =
        LongPreference("onedrive_last_sync_time", preferences, 0L)
    // Transient PKCE/OAuth state for the in-flight sign-in (not user-configurable)
    val onedrivePkceVerifier by lazy {
        StringPreference("onedrive_pkce_verifier", encryptedPreferences, "")
    }
    val onedriveOauthState by lazy {
        StringPreference("onedrive_oauth_state", encryptedPreferences, "")
    }

    val autoSaveAfterIdleTime =
        IntPreference(
            "autoSaveAfterIdleTime",
            preferences,
            5,
            -1,
            60 * 60 * 5,
            R.string.auto_save_after_idle_time,
        )

    val biometricLock =
        createEnumPreference(
            preferences,
            "biometricLock",
            BiometricLock.DISABLED,
            R.string.biometric_lock,
        )

    val iv = ByteArrayPreference("encryption_iv", preferences, null)
    val databaseEncryptionKey =
        EncryptedPassphrasePreference("database_encryption_key", preferences, ByteArray(0))
    val fallbackDatabaseEncryptionKey by lazy {
        ByteArrayPreference("fallback_database_encryption_key", encryptedPreferences, ByteArray(0))
    }
    val secureFlag =
        BooleanPreference("secureFlag", preferences, false, R.string.disallow_screenshots)

    val dataInPublicFolder =
        BooleanPreference("dataOnExternalStorage", preferences, false, R.string.data_in_public)

    val editNoteActivityTopActions =
        createEnumListPreference(
            preferences,
            "editNoteActivityTopActions",
            DEFAULT_EDIT_NOTE_TOP_ACTIONS,
        )

    val editNoteActivityBottomAction: EnumPreference<EditAction> =
        createEnumPreference(
            preferences,
            "editNoteActivityBottomAction",
            DEFAULT_EDIT_NOTE_BOTTOM_ACTION,
        )

    fun getSafeEditNoteActivityTopActions(): List<EditAction> {
        return editNoteActivityTopActions.value.let { actions ->
            if (actions.size != 3) {
                editNoteActivityTopActions.save(DEFAULT_EDIT_NOTE_TOP_ACTIONS)
                DEFAULT_EDIT_NOTE_TOP_ACTIONS
            } else {
                actions
            }
        }
    }

    /**
     * Tracks app-internal data schema/migration steps. 0 = initial state, no migrations run yet See
     * [DataSchemaMigrations.kt]
     */
    val dataSchemaId = IntPreference("dataSchemaId", preferences, 0, 0, Integer.MAX_VALUE)

    val defaultNoteColor = StringPreference("defaultNoteColor", preferences, BaseNote.COLOR_DEFAULT)

    fun setDataSchemaId(value: Int) {
        preferences.edit(true) { putInt(dataSchemaId.key, value) }
        dataSchemaId.refresh()
    }

    fun getWidgetData(id: Int) = preferences.getLong("widget:$id", 0)

    fun getWidgetNoteType(id: Int) =
        preferences.getString("widgetNoteType:$id", null)?.let { Type.valueOfOrDefault(it) }

    fun deleteWidget(id: Int) {
        preferences.edit(true) {
            remove("widget:$id")
            remove("widgetNoteType:$id")
        }
    }

    fun updateWidget(id: Int, noteId: Long, noteType: Type) {
        preferences.edit(true) {
            putLong("widget:$id", noteId)
            putString("widgetNoteType:$id", noteType.name)
            commit()
        }
    }

    fun getUpdatableWidgets(noteIds: LongArray? = null): List<Pair<Int, Long>> {
        val updatableWidgets = ArrayList<Pair<Int, Long>>()
        val pairs = preferences.all
        pairs.keys.forEach { key ->
            val token = "widget:"
            if (key.startsWith(token)) {
                val end = key.substringAfter(token)
                val id = end.toIntOrNull()
                if (id != null) {
                    val value = pairs[key] as? Long
                    if (value != null) {
                        if (noteIds == null || noteIds.contains(value)) {
                            updatableWidgets.add(Pair(id, value))
                        }
                    }
                }
            }
        }
        return updatableWidgets
    }

    fun showDateCreated(): Boolean {
        return dateFormat.value != DateFormat.NONE ||
            timeFormat.value != TimeFormat.NONE
    }

    /** Keep the selected provider and its background work policy in a single preference commit. */
    internal fun configureSync(provider: String, enabled: Boolean, autoSync: Boolean) {
        require(provider == PROVIDER_WEBDAV || provider == PROVIDER_ONEDRIVE || provider == PROVIDER_GITHUB)
        if (!enabled && syncProvider.value != provider) return
        val active = if (enabled) provider else PROVIDER_NONE
        preferences.edit(commit = true) {
            putString("sync_provider", active)
            putBoolean("webdav_sync_enabled", active == PROVIDER_WEBDAV)
            putBoolean("webdav_auto_sync", active == PROVIDER_WEBDAV && autoSync)
            putBoolean("onedrive_sync_enabled", active == PROVIDER_ONEDRIVE)
            putBoolean("onedrive_auto_sync", active == PROVIDER_ONEDRIVE && autoSync)
            putBoolean("github_sync_enabled", active == PROVIDER_GITHUB)
            putBoolean("github_auto_sync", active == PROVIDER_GITHUB && autoSync)
        }
        syncProvider.refresh()
        webdavSyncEnabled.refresh()
        webdavAutoSync.refresh()
        onedriveSyncEnabled.refresh()
        onedriveAutoSync.refresh()
        githubSyncEnabled.refresh()
        githubAutoSync.refresh()
    }

    private fun isSyncSetting(key: String) =
        key == "sync_provider" || key.startsWith("github_") || key.startsWith("webdav_") ||
            key.startsWith("onedrive_")

    fun toJsonString(): String {
        val jsonObject = JSONObject()
        for ((key, value) in preferences.all) {
            if (isSyncSetting(key) || key == biometricLock.key || key == iv.key || key == databaseEncryptionKey.key) {
                continue
            }
            when (value) {
                is Collection<*> -> jsonObject.put(key, JSONArray(value))
                is Enum<*> -> jsonObject.put(key, value.name.toCamelCase())
                else -> jsonObject.put(key, value)
            }
        }
        return jsonObject.toString(4)
    }

    fun import(context: Context, uri: Uri): Boolean =
        context.importPreferences(uri, preferences, ::isSyncSetting).also { if (it) reload() }

    fun reset() {
        preferences.edit().clear().commit()
        encryptedPreferences.edit().clear().apply()
        SyncAlarmScheduler.cancel(context)
        SyncJournal.clear(context)
        backupPassword.refresh()
        githubToken.refresh()
        webdavPassword.refresh()
        onedriveAccessToken.refresh()
        onedriveRefreshToken.refresh()
        onedriveOauthState.refresh()
        onedrivePkceVerifier.refresh()
        listOf(syncProvider, githubRepository, githubBranch, githubSyncEnabled, githubAutoSync,
            githubLastSyncTime, githubSyncFailed, webdavUrl, webdavUsername, webdavSyncEnabled,
            webdavAutoSync, webdavLastSyncTime, onedriveSyncEnabled, onedriveAutoSync,
            onedriveLastSyncTime, onedriveAccount, onedriveTokenExpiresAt).forEach { it.refresh() }
        dataInPublicFolder.refresh()
        theme.refresh()
        reload()
        startView.refresh()
    }

    val isLockEnabled: Boolean
        get() = biometricLock.value == BiometricLock.ENABLED

    private fun reload() {
        setOf(
                textSizeNoteEditor,
                textSizeOverview,
                dateFormat,
                timeFormat,
                notesView,
                notesSorting,
                listItemSorting,
                secureFlag,
                labelsHidden,
                foldersHidden,
                labelTagsHiddenInOverview,
                compressImagesOnInsert,
                compressExistingImages,
                maxLabels,
                autoSaveAfterIdleTime,
                autoRemoveDeletedNotesAfterDays,
                editNoteActivityTopActions,
                editNoteActivityBottomAction,
                defaultNoteColor,
                markdownByDefault,
                agentApiHost,
            )
            .forEach { it.refresh() }
    }

    companion object {
        private const val TAG = "MemoXPreferences"
        const val EMPTY_PATH = "emptyPath"
        const val START_VIEW_DEFAULT = ""
        const val START_VIEW_UNLABELED = "cool.hin.memox.startview.UNLABELED"

        const val PROVIDER_NONE = ""
        const val PROVIDER_WEBDAV = "webdav"
        const val PROVIDER_GITHUB = "github"
        const val PROVIDER_ONEDRIVE = "onedrive"

        val DEFAULT_EDIT_NOTE_TOP_ACTIONS =
            listOf(EditAction.SEARCH, EditAction.LABELS, EditAction.SHARE)
        // 底部栏不再渲染任何可配置快捷动作（仅 撤销/重做 + 三点菜单）；此默认值仅作历史偏好
        // 读取用途、不再影响底部栏显示。导出等所有动作一律收在三点菜单内（sheet 传 null）。
        val DEFAULT_EDIT_NOTE_BOTTOM_ACTION = EditAction.EXPORT

        @Volatile private var instance: MemoXPreferences? = null

        fun getInstance(context: Context): MemoXPreferences {
            return instance
                ?: synchronized(this) {
                    instance ?: MemoXPreferences(context.applicationContext).also { instance = it }
                }
        }
    }
}

val MemoXPreferences.autoSortByCheckedEnabled
    get() = listItemSorting.value.isAutoSortChecked
