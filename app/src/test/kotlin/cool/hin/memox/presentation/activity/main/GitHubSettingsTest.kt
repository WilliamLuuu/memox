package cool.hin.memox.presentation.activity.main

import android.app.Application
import android.content.DialogInterface
import android.net.Uri
import android.os.Looper
import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import com.google.android.material.switchmaterial.SwitchMaterial
import cool.hin.memox.R
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.presentation.activity.main.fragment.settings.GitHubSettingsDialog
import cool.hin.memox.presentation.activity.main.fragment.settings.saveGitHubConfiguration
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_NONE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class GitHubSettingsTest {
    private val host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get().apply {
        setTheme(R.style.AppTheme)
    }
    private val prefs = MemoXPreferences.getInstance(host)
    private val fragments = host.supportFragmentManager

    @After
    fun disconnect() {
        val provider = prefs.syncProvider.value
        if (provider.isNotEmpty()) SyncRouter.configure(host, provider, enabled = false, autoSync = false)
        prefs.githubRepository.save("")
        prefs.githubLastSyncTime.save(0L)
        prefs.githubSyncFailed.save(false)
        prefs.markdownByDefault.save(false)
    }

    @Test
    fun accountSheetOpensDisabledFormAndNeverRestoresTypedToken() {
        val sheet = AccountSheetDialog()
        sheet.showNow(fragments, AccountSheetDialog.TAG)
        sheet.requireView().findViewById<View>(R.id.githubRow).performClick()
        fragments.executePendingTransactions()
        val dialog = (fragments.findFragmentByTag(GitHubSettingsDialog.TAG) as GitHubSettingsDialog)
            .requireDialog().window!!.decorView
        assertFalse(dialog.findViewById<SwitchMaterial>(R.id.githubSyncEnabledSwitch).isChecked)
        assertFalse(dialog.findViewById<SwitchMaterial>(R.id.githubAutoSyncSwitch).isChecked)
        assertFalse(dialog.findViewById<View>(R.id.githubSyncNowButton).isEnabled)
        assertTrue(dialog.findViewById<View>(R.id.githubTestConnectionButton).isEnabled)
        assertEquals("main", dialog.findViewById<EditText>(R.id.githubBranchInput).text.toString())

        val token = dialog.findViewById<EditText>(R.id.githubTokenInput)
        token.setText("local-fixture")
        val state = SparseArray<Parcelable>()
        dialog.saveHierarchyState(state)
        assertNull(state[token.id])
        assertFalse(prefs.toJsonString().contains("local-fixture"))
    }

    @Test
    fun invalidTestAndSaveKeepExistingProviderAndUnsavedChangesLocal() {
        SyncRouter.configure(host, PROVIDER_WEBDAV, enabled = true, autoSync = false)
        val fragment = GitHubSettingsDialog()
        fragment.showNow(fragments, GitHubSettingsDialog.TAG)
        val dialog = fragment.requireDialog() as AlertDialog
        shadowOf(Looper.getMainLooper()).idle()
        dialog.findViewById<EditText>(R.id.githubRepositoryInput)!!.setText("https://example.org/repo")
        dialog.findViewById<EditText>(R.id.githubTokenInput)!!.setText("local-fixture")
        dialog.findViewById<View>(R.id.githubTestConnectionButton)!!.performClick()
        assertTrue(dialog.findViewById<TextView>(R.id.githubStatusText)!!.text.isNotEmpty())
        dialog.findViewById<SwitchMaterial>(R.id.githubSyncEnabledSwitch)!!.performClick()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        assertTrue(dialog.isShowing)
        assertEquals(PROVIDER_WEBDAV, prefs.syncProvider.value)
        assertFalse(prefs.githubSyncEnabled.value)
        assertEquals("", prefs.githubRepository.value)
    }

    @Test
    fun failedTokenReplacementPreservesAutomaticSyncAndTarget() = runBlocking {
        prefs.githubRepository.save("owner/notes")
        prefs.githubLastSyncTime.save(123L)
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = true)
        val saved = prefs.saveGitHubConfiguration(host, "owner/new", "new-branch", "replacement", autoSync = false) {
            throw SecurityException("Keystore unavailable")
        }
        assertFalse(saved)
        assertEquals(PROVIDER_GITHUB, SyncRouter.autoSyncProvider(prefs))
        assertTrue(prefs.githubSyncEnabled.value)
        assertTrue(prefs.githubAutoSync.value)
        assertEquals("owner/notes", prefs.githubRepository.getFreshValue())
        assertEquals("main", prefs.githubBranch.getFreshValue())
        assertEquals(123L, prefs.githubLastSyncTime.getFreshValue())
    }

    @Test
    fun disablingStopsBackgroundSyncEvenWithInvalidDraftAndPreservesLastSuccess() {
        prefs.githubRepository.save("owner/notes")
        prefs.githubLastSyncTime.save(1_700_000_000_000L)
        prefs.githubSyncFailed.save(true)
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = true)
        val fragment = GitHubSettingsDialog()
        fragment.showNow(fragments, GitHubSettingsDialog.TAG)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = fragment.requireDialog() as AlertDialog
        assertEquals("", dialog.findViewById<EditText>(R.id.githubTokenInput)!!.text.toString())
        assertTrue(dialog.findViewById<View>(R.id.githubClearTokenButton)!!.isShown)
        assertTrue(dialog.findViewById<TextView>(R.id.githubStatusText)!!.text.isNotEmpty())
        assertTrue(dialog.findViewById<TextView>(R.id.githubLastSyncText)!!.text.isNotEmpty())
        dialog.findViewById<EditText>(R.id.githubRepositoryInput)!!.setText("invalid")
        dialog.findViewById<SwitchMaterial>(R.id.githubSyncEnabledSwitch)!!.performClick()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        assertEquals(PROVIDER_NONE, prefs.syncProvider.value)
        assertFalse(SyncRouter.syncNow(host))
        assertFalse(prefs.githubAutoSync.value)
        assertEquals("owner/notes", prefs.githubRepository.value)
        assertEquals(1_700_000_000_000L, prefs.githubLastSyncTime.value)
    }

    @Test
    fun manualOnlyModeAndProviderSwitchPreventStaleBackgroundSync() {
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = false)
        assertFalse(SyncRouter.syncNow(host))
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = true)
        assertEquals(PROVIDER_GITHUB, SyncRouter.autoSyncProvider(prefs))
        SyncRouter.configure(host, PROVIDER_ONEDRIVE, enabled = true, autoSync = true)
        assertFalse(prefs.githubSyncEnabled.value)
        assertFalse(prefs.githubAutoSync.value)
        assertEquals(PROVIDER_ONEDRIVE, SyncRouter.autoSyncProvider(prefs))
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = false, autoSync = false)
        assertEquals(PROVIDER_ONEDRIVE, SyncRouter.autoSyncProvider(prefs))
        SyncRouter.configure(host, PROVIDER_WEBDAV, enabled = true, autoSync = true)
        assertFalse(prefs.onedriveSyncEnabled.value)
        assertFalse(prefs.onedriveAutoSync.value)
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = true)
        assertFalse(prefs.webdavSyncEnabled.value)
        assertFalse(prefs.webdavAutoSync.value)
        prefs.syncProvider.save(PROVIDER_NONE)
        try {
            assertEquals(PROVIDER_NONE, SyncRouter.autoSyncProvider(prefs))
            assertFalse(SyncRouter.syncNow(host))
        } finally {
            prefs.syncProvider.save(PROVIDER_GITHUB)
        }
    }

    @Test
    fun importingSettingsCannotRetargetExistingLocalCredentialsOrEnableAutoSync() {
        prefs.githubRepository.save("local/notes")
        val source = File(host.cacheDir, "settings.json")
        source.writeText(
            """{"sync_provider":"github","github_repository":"foreign/repo","github_auto_sync":true,
                "github_sync_enabled":true,"github_token":"local-fixture","webdav_url":"https://example.org/",
                "markdownByDefault":true}"""
        )
        assertTrue(prefs.import(host, Uri.fromFile(source)))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.markdownByDefault.value)
        assertEquals(PROVIDER_NONE, prefs.syncProvider.getFreshValue())
        assertFalse(prefs.githubAutoSync.getFreshValue())
        assertFalse(prefs.githubSyncEnabled.getFreshValue())
        assertEquals("local/notes", prefs.githubRepository.getFreshValue())
        assertEquals("", prefs.webdavUrl.getFreshValue())
        assertFalse(prefs.toJsonString().contains("local-fixture"))
    }
}
