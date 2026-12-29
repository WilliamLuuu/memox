package cool.hin.memox.presentation.activity.main

import android.app.Application
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.android.material.snackbar.Snackbar
import cool.hin.memox.R
import cool.hin.memox.data.sync.SyncFailure
import cool.hin.memox.data.sync.SyncJournal
import cool.hin.memox.data.sync.SyncReport
import cool.hin.memox.data.sync.SyncResult
import cool.hin.memox.data.sync.SyncRouter
import cool.hin.memox.databinding.DialogSyncCenterBinding
import cool.hin.memox.presentation.activity.main.fragment.settings.ManualSyncModel
import cool.hin.memox.presentation.activity.main.fragment.settings.SettingsFragment
import cool.hin.memox.presentation.activity.main.fragment.settings.SyncCenterDialog
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_GITHUB
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_ONEDRIVE
import cool.hin.memox.presentation.viewmodel.preference.MemoXPreferences.Companion.PROVIDER_WEBDAV
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncCenterDialogTest {
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val host = controller.get().apply { setTheme(R.style.AppTheme) }
    private val prefs = MemoXPreferences.getInstance(host)
    private val fragments = host.supportFragmentManager
    private val timestamp = 1_756_321_000_000L

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        val active = SyncJournal.active(host)
        if (active.isNotEmpty()) SyncRouter.configure(host, active, enabled = false, autoSync = false)
        SyncJournal.clear(host)
        prefs.githubRepository.save("")
        prefs.webdavUrl.save("")
        prefs.onedriveAccount.save("")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun center(manager: FragmentManager = fragments): DialogSyncCenterBinding {
        manager.executePendingTransactions()
        val dialog = manager.fragments.filterIsInstance<SyncCenterDialog>().single()
        assertTrue(dialog.requireDialog().isShowing)
        return DialogSyncCenterBinding.bind(dialog.requireView())
    }

    private fun record(failure: SyncFailure?, changed: Boolean = true) {
        val report = SyncReport(
            timestamp = timestamp, uploaded = 3, downloaded = 7,
            sentBytes = 123L, receivedBytes = 456L, failure = failure,
        )
        SyncJournal.record(host, SyncJournal.target(host), report, changed = changed)
    }

    @Test fun trashUndoButtonAndTimeoutGiveDifferentDecisions() = runBlocking {
        val root = host.findViewById<View>(android.R.id.content)
        val looper = shadowOf(Looper.getMainLooper())
        val undo = async(start = CoroutineStart.UNDISPATCHED) { root.offerDeletionUndo(2) }
        looper.idleFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        val button = root.findViewById<View>(com.google.android.material.R.id.snackbar_action)
        assertTrue(button.isShown)
        button.performClick()
        assertTrue(undo.await())
        looper.idleFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        val timeout = async(start = CoroutineStart.UNDISPATCHED) { root.offerDeletionUndo(1) }
        looper.idleFor(5, java.util.concurrent.TimeUnit.SECONDS)
        yield()
        assertTrue(timeout.isCompleted)
        assertFalse(timeout.await())
    }

    @Test fun replacingAQueuedUndoWithoutShowingItStillEndsTheDeletion() = runBlocking {
        val root = host.findViewById<View>(android.R.id.content)
        val looper = shadowOf(Looper.getMainLooper())
        Snackbar.make(root, "first", Snackbar.LENGTH_INDEFINITE).show()
        looper.idleFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        val undo = async(start = CoroutineStart.UNDISPATCHED) { root.offerDeletionUndo(1) }
        // A third show() replaces the pending bar before the first dismissal is dispatched.
        val replacement = Snackbar.make(root, "replacement", Snackbar.LENGTH_INDEFINITE)
        replacement.show()
        try {
            looper.idleFor(10, java.util.concurrent.TimeUnit.SECONDS)
            yield()
            assertTrue(replacement.isShown)
            assertTrue(undo.isCompleted)
            assertFalse(undo.await())
        } finally {
            replacement.dismiss()
            undo.cancel()
        }
    }

    @Test fun editingPageShowsBatchCompressionOnlyWhenInsertCompressionIsOn() {
        val initial = prefs.compressImagesOnInsert.value
        try {
            val settings = SettingsFragment().apply {
                arguments = bundleOf(SettingsFragment.EXTRA_SETTINGS_CATEGORY to SettingsFragment.CATEGORY_EDITING)
            }
            fragments.beginTransaction().add(android.R.id.content, settings).commitNow()
            val row = settings.requireView().findViewById<View>(R.id.CompressExistingImages)
            prefs.compressImagesOnInsert.save(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(row.isShown)
            prefs.compressImagesOnInsert.save(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(row.isShown)
        } finally {
            prefs.compressImagesOnInsert.save(initial)
        }
    }

    @Test
    fun settingsSyncPageOpensOneCenterAndExplainsHowToConnect() {
        val settings = SettingsFragment().apply {
            arguments = bundleOf(SettingsFragment.EXTRA_SETTINGS_CATEGORY to SettingsFragment.CATEGORY_BACKUP)
        }
        fragments.beginTransaction().add(android.R.id.content, settings).commitNow()
        val row = settings.requireView().findViewById<View>(R.id.SyncCenter)
        assertTrue(row.isShown)
        row.performClick()
        row.performClick()
        val ui = center(settings.childFragmentManager)
        assertEquals(host.getString(R.string.sync_center_disconnected), ui.syncProvider.text.toString())
        assertFalse(ui.syncNow.isEnabled)
        assertFalse(ui.syncHistory.isVisible)
        assertFalse(ui.syncTraffic.isVisible)
    }

    @Test
    fun accountEntryDismissesSheetAndOffersHistoryOnlyForGitHub() {
        prefs.githubRepository.save("local/fixture")
        SyncRouter.configure(host, PROVIDER_GITHUB, enabled = true, autoSync = true)
        val account = AccountSheetDialog()
        account.showNow(fragments, AccountSheetDialog.TAG)
        account.requireView().findViewById<View>(R.id.syncCenterRow).performClick()
        val ui = center()
        assertFalse(account.isAdded)
        assertTrue(ui.syncHistory.isVisible)
        assertEquals(host.getString(R.string.github_sync), ui.syncProvider.text.toString())
        val interval = SyncJournal.intervalMinutes(host)
        assertTrue(interval > 0)
        assertEquals(host.getString(R.string.sync_center_interval, interval), ui.syncSchedule.text.toString())
        record(null, changed = false)
        shadowOf(Looper.getMainLooper()).idle()
        val slower = SyncJournal.intervalMinutes(host)
        assertTrue(slower > interval)
        assertEquals(host.getString(R.string.sync_center_interval, slower), ui.syncSchedule.text.toString())
        record(SyncFailure.AUTH)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(host.getString(R.string.sync_center_auth), ui.syncFailure.text.toString())
        prefs.onedriveAccount.save("fixture@example.invalid")
        SyncRouter.configure(host, PROVIDER_ONEDRIVE, enabled = true, autoSync = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(host.getString(R.string.onedrive_sync), ui.syncProvider.text.toString())
        assertFalse(ui.syncHistory.isVisible)
        assertFalse(ui.syncFailure.isVisible)
        assertFalse(ui.syncTraffic.isVisible)
        assertEquals(host.getString(R.string.sync_center_no_report), ui.syncResult.text.toString())
    }

    @Test
    fun attachmentsPreferenceSurvivesReopeningAndCanBeTurnedOff() {
        SyncCenterDialog.open(fragments)
        val ui = center()
        assertFalse(ui.syncLazyAttachments.isChecked)
        ui.syncLazyAttachments.performClick()
        assertTrue(SyncJournal.lazyAttachments(host))
        ui.syncClose.performClick()
        fragments.executePendingTransactions()
        SyncCenterDialog.open(fragments)
        val reopened = center()
        assertTrue(reopened.syncLazyAttachments.isChecked)
        // Dragging the thumb changes the checked state without dispatching a click.
        reopened.syncLazyAttachments.isChecked = false
        assertFalse(SyncJournal.lazyAttachments(host))
    }

    @Test
    fun retryRunsOnceAcrossReopeningAndUpdatesTheReportWithoutEnablingAutoSync() {
        prefs.webdavUrl.save("https://example.invalid/notes/")
        SyncRouter.configure(host, PROVIDER_WEBDAV, enabled = true, autoSync = false)
        record(SyncFailure.NETWORK)
        val finish = CompletableDeferred<Unit>()
        var attempts = 0
        val factory = viewModelFactory {
            initializer {
                ManualSyncModel {
                    attempts++
                    finish.await()
                    record(null)
                    SyncResult.Success("local fixture")
                }
            }
        }
        ViewModelProvider(host, factory)[ManualSyncModel::class.java]
        SyncCenterDialog.open(fragments)
        val ui = center()
        assertEquals(host.getString(R.string.webdav_sync), ui.syncProvider.text.toString())
        assertEquals(host.getString(R.string.sync_center_off), ui.syncSchedule.text.toString())
        val time = DateFormat.getDateTimeInstance().format(Date(timestamp))
        assertEquals(host.getString(R.string.sync_center_failed, time), ui.syncResult.text.toString())
        assertEquals(host.getString(R.string.sync_center_network), ui.syncFailure.text.toString())
        assertTrue(ui.syncFailure.isVisible)
        assertEquals(host.getString(R.string.sync_center_retry), ui.syncNow.text.toString())
        assertTrue(ui.syncNow.isEnabled)
        ui.syncNow.performClick()
        ui.syncNow.performClick()
        assertFalse(ui.syncNow.isEnabled)
        assertEquals(1, attempts)
        ui.syncClose.performClick()
        fragments.executePendingTransactions()
        SyncCenterDialog.open(fragments)
        val reopened = center()
        assertFalse(reopened.syncNow.isEnabled)
        reopened.syncNow.performClick()
        assertEquals(1, attempts)
        finish.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(prefs.webdavAutoSync.getFreshValue())
        assertTrue(reopened.syncNow.isEnabled)
        assertEquals(host.getString(R.string.sync_center_now), reopened.syncNow.text.toString())
        assertFalse(reopened.syncFailure.isVisible)
        assertEquals(host.getString(R.string.sync_center_success, time), reopened.syncResult.text.toString())
        assertEquals(host.getString(R.string.sync_center_notes, 3, 7), reopened.syncNotes.text.toString())
        val sent = Formatter.formatFileSize(host, 123L)
        val received = Formatter.formatFileSize(host, 456L)
        assertEquals(host.getString(R.string.sync_center_traffic, sent, received), reopened.syncTraffic.text.toString())
        assertTrue(reopened.syncTraffic.isVisible)
    }
}
