package org.matrix.vector.manager.ui.screens.home
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.matrix.vector.manager.data.repository.LaunchShortcut
import org.matrix.vector.manager.data.repository.ManagerInstallStep
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.data.model.ManagerCopy
import org.matrix.vector.manager.di.ServiceLocator
import org.matrix.vector.manager.ipc.DaemonClient
import org.matrix.vector.manager.logE
import org.matrix.vector.manager.logW
import org.matrix.vector.manager.ui.components.FrameworkState

/** A specific reason the framework is degraded, so the UI never has to say merely "something". */
enum class HealthIssue {
    SepolicyNotLoaded,
    SystemServerNotInjected,
    Dex2oatWrapperBroken,
}



private fun hyperOsRuntimePresent(): Boolean =
    java.io.File("/system_ext/bin/hyos_spawner").exists() ||
        java.io.File("/system/bin/hyos_spawner").exists()
data class FrameworkStatus(
    val state: FrameworkState = FrameworkState.Checking,
    val versionName: String? = null,
    val versionCode: Long = 0,
    val apiVersion: Int? = null,
    val issues: List<HealthIssue> = emptyList(),
    val dex2oatWrapperState: Int = IManagerService.DEX2OAT_OK,
    val hyosState: Int = IManagerService.HYOS_UNAVAILABLE,
    val hyosScopedApps: Int = -1,
    val sepolicyLoaded: Boolean = false,
    val systemServerInjected: Boolean = false,
    /**
     * Which build the running framework is: what commit it came from and where it was built.
     *
     * The version code is a commit count, so it cannot tell a branch build from the official build
     * of the same depth — and the framework and the manager are flashed separately, so they are
     * not always the same build. Naming both is the difference between a bug report that can be
     * placed and one that cannot. The commit leads: a CI build reads `93d66473-JingMatrix-Covector`,
     * a clean local one the bare hash, and a local build from a modified tree marks the machine
     * that made it with a `+`. Taken apart by `buildStamp`; nothing compares it as a string.
     */
    val commit: String? = null,
) {
    val versionLabel: String?
        get() = versionName?.let { if (versionCode > 0) "$it ($versionCode)" else it }

    /**
     * Whether there is a daemon this manager can actually ask anything.
     *
     * Not `state != Inactive`, which is what the two callers used to test and which
     * [FrameworkState.Mismatched] would answer wrongly: there a framework is plainly running and
     * simply speaking a generation of the interface this build does not, so every transaction
     * fails. Anything gated on being able to *use* the daemon belongs here rather than on a
     * comparison a later state can slip past.
     */
    val daemonUsable: Boolean
        get() = state != FrameworkState.Inactive && state != FrameworkState.Mismatched
}

/**
 * How the manager can be reached on this device.
 *
 * Parasitically it is not installed, so the launcher has nothing to show — which is what #815
 * reported. Four routes lead back in: a pinned shortcut, an installed copy, the status
 * notification, and the two that need no setup at all, the dialer code and the root manager's
 * action button. The first three are what the status page offers, and the fields below decide
 * which are worth offering — any one of them already solves it, and a launcher that refuses pin
 * requests rules the first out entirely.
 */
data class ManagerPresence(
    /** Injected into the host rather than installed. False leaves nothing here to offer. */
    val parasitic: Boolean = true,
    val shortcutSupported: Boolean = false,
    /**
     * A shortcut on the home screen the reader is looking at *now*.
     *
     * Deliberately narrower than "a shortcut exists": a pin does not follow the reader to a launcher
     * they install later, so a device that has switched launchers has a route the platform still
     * reports and a home screen with nothing on it — #883. See LaunchShortcut.isPinnedHere.
     */
    val shortcutPinned: Boolean = false,
    /**
     * Which copy of the manager is installed beside this one, if any.
     *
     * Three answers rather than a boolean because a copy of another build is both at once: it is a
     * route back in, so nothing here should press for another, and it is not this build, so the row
     * offering the install has something left to offer. See [ManagerCopy] for why the version code
     * alone cannot separate the last two.
     */
    val manager: ManagerCopy = ManagerCopy.Absent,
    /**
     * The status notification is a way in, not only a status.
     *
     * Its content intent opens the manager — see the daemon's NotificationManager — so a device
     * showing it is a device with a tap-sized route back, and it is on by default. Leaving it out
     * of this made the first-launch prompt claim there was no way back in to a reader who was
     * looking at one.
     *
     * Seeded to what the daemon itself would answer for a device where nobody has touched the
     * preference — PreferenceStore.isStatusNotificationEnabled reads the stored value `?: true` —
     * because this seed is the answer until the daemon's own has come back, which on a launch that
     * has no binder yet is nine round trips away rather than one. Seeded false it said the opposite
     * of what was sitting in the shade.
     */
    val notificationEnabled: Boolean = true,
    /**
     * False until the daemon has actually answered [notificationEnabled].
     *
     * [unreachable] is a claim about a device, and it must not be made before the read that would
     * settle it has come back. How long that takes depends on which of the two arrived first, this
     * ViewModel or the binder. With a binder already in hand, `init` issues the toggle read through
     * `refreshPresence` before `refreshStatus` asks for anything, and the wait is one cheap round
     * trip; with a binder that lands later, that call found nothing to ask and returned, and the
     * read that answers is the one the `service` collect makes once `refreshStatus`'s eight
     * sequential round trips are done. The second window is long enough to be seen. The seed above
     * is what makes both harmless today; this is what keeps them harmless if the seed is ever wrong
     * again, because not knowing and knowing there is no way in are not the same thing and only the
     * second is worth a modal.
     */
    val notificationKnown: Boolean = false,
    /** One of the IManagerService.ROOT_* constants, for naming the action button's owner. */
    val rootImplementation: Int = 0,
) {
    /**
     * True when opening the manager currently depends on remembering how.
     *
     * False while [notificationKnown] is false as well. The only thing that reads this puts a
     * scrimmed dialog in front of the reader, and an unanswered question is not a missing route.
     *
     * That term withholds nothing an answer has justified: both writers of [notificationEnabled]
     * set [notificationKnown] in the same update, so a false [notificationEnabled] already implies
     * the daemon answered. What keeps the dialog away from a device whose daemon never answers at
     * all is the optimistic seed, and deliberately — HomeScreen already declines to draw it while
     * the framework reads inactive, and the offer to install a manager APK is one only a live
     * daemon can hand over.
     */
    val unreachable: Boolean
        get() =
            notificationKnown &&
                parasitic &&
                !shortcutPinned &&
                !manager.installed &&
                !notificationEnabled
}

data class DeviceInfo(
    val androidRelease: String = Build.VERSION.RELEASE ?: "",
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val device: String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
    val abi: String = Build.SUPPORTED_ABIS.firstOrNull() ?: "",
)

class HomeViewModel(
    private val daemon: DaemonClient,
) : ViewModel() {

    private val _status = MutableStateFlow(FrameworkStatus())
    val status: StateFlow<FrameworkStatus> = _status.asStateFlow()

    val device = DeviceInfo()

    // --- how the manager can be reached -------------------------------------------------------
    // Above `init` on purpose: a Kotlin class body initialises top to bottom, so the refresh in
    // `init` would run against a `_presence` that does not exist yet — it writes there
    // synchronously, before it launches anything. The two framework toggles are here for the same
    // concern rather than the same certainty: `init` reaches `refreshToggles` through
    // `refreshPresence`, and `viewModelScope` dispatches on `Main.immediate`, so that body starts
    // running on the thread that is still constructing this object instead of being posted for
    // later. What saves it is what it does first rather than where these flows sit — it writes
    // nothing until a `runIpc` has answered, and `runIpc` is a `withContext(Dispatchers.IO)` that
    // always dispatches — so declared below `init` it would be one changed first statement away
    // from writing to a null.

    private val _presence = MutableStateFlow(ManagerPresence())

    // True is the daemon's own default for `enable_status_notification` — PreferenceStore reads the
    // stored value `?: true` — so the switch shows what the framework is doing on a device where
    // nobody has touched it rather than reading "off" until the daemon answers. A switch that reads
    // off while the notification is sitting in the shade is worse than one that briefly reads
    // optimistically: the first contradicts something the reader can see.
    private val _statusNotification = MutableStateFlow(true)
    val statusNotification: StateFlow<Boolean> = _statusNotification.asStateFlow()

    // True is the platform's own default for `show_hidden_icon_apps_enabled`, so the switch shows
    // what the system is doing on a device where nobody has touched it rather than reading "off"
    // until the daemon answers.
    private val _hiddenIcon = MutableStateFlow(true)
    val hiddenIcon: StateFlow<Boolean> = _hiddenIcon.asStateFlow()

    /**
     * How this manager can be opened, and how it currently is.
     *
     * Read from the launcher and the package manager rather than remembered, because both can
     * change while the app is not running: a shortcut can be dragged off the home screen, and the
     * manager can be installed or uninstalled from anywhere.
     */
    val presence: StateFlow<ManagerPresence> = _presence.asStateFlow()

    val managerInstall: StateFlow<ManagerInstallStep> = ServiceLocator.managerInstaller.state

    /** Set once the reader has said they do not want to be offered a launcher icon again. */
    val launcherPromptDismissed: StateFlow<Boolean>
        get() = ServiceLocator.settings.launcherPromptDismissed

    fun refreshPresence() {
        val context = ServiceLocator.context
        _presence.update {
            // Everything here is answered locally, so it stays synchronous and the first frame is
            // already right. The notification and the root implementation come from the daemon and
            // are folded in as they arrive, leaving whatever was last known in the meantime. Which
            // build the installed manager is belongs to that second group and only half of it is
            // asked for here: the package either exists or it does not, and the installer repeats
            // what it last compared rather than comparing again on this thread.
            it.copy(
                parasitic = LaunchShortcut.isParasitic(context),
                shortcutSupported = LaunchShortcut.isSupported(context),
                shortcutPinned = LaunchShortcut.isPinnedHere(context),
                manager = ServiceLocator.managerInstaller.installedManager(),
            )
        }
        viewModelScope.launch {
            // The toggles first, because one of them decides whether the "no way back in" prompt is
            // drawn at all while the root implementation only names a button on the card that
            // explains the ways in. On a launch that already has a binder this is the first daemon
            // read the ViewModel starts, ahead of `refreshStatus`'s: `init` calls `refreshPresence`
            // before it begins collecting, and `Main.immediate` runs this body inline on the
            // constructing thread. It is also the only retry the toggle reads ever get — arriving
            // at Home or at the status page is the moment a stale switch would be looked at, and it
            // is a moment somebody chose, unlike a timer.
            refreshToggles()
            val root = daemon.getRootImplementation().getOrNull()
            if (root != null) _presence.update { it.copy(rootImplementation = root) }
            // Last, because nothing above waits on it and it is the one read here that can run to
            // seconds and to tens of megabytes: an installed copy wearing this build's own version
            // code is only settled by hashing both APKs. Until it lands the row shows that copy's
            // last known verdict, which for a copy nothing has touched since is still right.
            val manager = ServiceLocator.managerInstaller.refreshInstalledManager()
            _presence.update { it.copy(manager = manager) }
        }
    }

    /** Removes the copy of the manager whose signature is refusing the install. */
    fun removeConflictingManager() {
        viewModelScope.launch {
            ServiceLocator.managerInstaller.removeConflicting()
            refreshPresence()
        }
    }

    /**
     * Asks the launcher to pin a Covector icon.
     *
     * Returns whether the request was accepted, not whether an icon appeared: the launcher puts its
     * own confirmation in front of the user, and may never come back. When it does,
     * [refreshPresence] runs and the row that offered this reports that it is done.
     */
    fun requestShortcut(): Boolean =
        LaunchShortcut.request(ServiceLocator.context) { refreshPresence() }

    fun installManagerApp() {
        viewModelScope.launch {
            ServiceLocator.managerInstaller.install()
            refreshPresence()
        }
    }

    fun acknowledgeManagerInstall() = ServiceLocator.managerInstaller.acknowledge()

    fun dismissLauncherPrompt() = ServiceLocator.settings.dismissLauncherPrompt()

    init {
        refreshPresence()
        // The binder may arrive after this ViewModel exists — injection order is not ours to
        // control — so status is re-derived whenever it changes rather than read once in init.
        viewModelScope.launch {
            // Both flows, because a refused binder leaves `service` null and only moves
            // `peerDescriptor`. Collecting `service` alone would see no change at all — it was
            // already null — and the header would sit on "not activated" for a framework that is
            // running and simply out of step with this build.
            combine(ServiceLocator.service, ServiceLocator.peerMismatch) { service, _ -> service }
                .collect { service ->
                    refreshStatus(service)
                    // Both switches on the status page hold the daemon's state rather than ours,
                    // and the binder is what they need. This runs for every binder, including one
                    // already in hand when `refreshPresence` ran above — a second read of two
                    // idempotent values — and it is here for the one that arrives afterwards,
                    // which that call found nothing to ask about and returned. Nor is it the last
                    // such moment: `refreshPresence` asks again whenever a screen that shows them
                    // is opened, since this flow does not emit a second time while one binder
                    // stays alive.
                    if (service != null) refreshToggles()
                }
        }
    }

    private suspend fun refreshStatus(service: IManagerService?) {
        if (service == null || !daemon.isAlive) {
            // A binder did arrive and was refused for speaking a different generation of the
            // interface, which is not the same thing as there being no framework — and saying "not
            // activated" for it sends the reader to reinstall something that is already running.
            val mismatch = ServiceLocator.peerMismatch.value
            _status.value =
                FrameworkStatus(
                    state =
                        if (mismatch != null) FrameworkState.Mismatched else FrameworkState.Inactive
                )
            return
        }

        // Run independent daemon binder reads concurrently instead of sequentially.
        val (versionName, commit, versionCode, api, sepolicyResult, systemServerResult, dex2oat, inliningDisabled, hyosState) =
            coroutineScope {
                val versionNameDef = async { daemon.getFrameworkVersionName().getOrNull() }
                val commitDef = async { daemon.getBuildStamp().getOrNull() }
                val versionCodeDef = async {
                    daemon
                        .getFrameworkVersionCode()
                        .onFailure { e ->
                            logW("status: framework version code unavailable, update check skipped", e)
                        }
                        .getOrDefault(0L)
                }
                val apiDef = async { daemon.getLibxposedApiVersion().getOrNull() }
                val sepolicyDef = async { daemon.isSepolicyLoaded() }
                val systemServerDef = async { daemon.isSystemServerAttached() }
                val dex2oatDef = async {
                    daemon.getDex2OatWrapperState().getOrDefault(IManagerService.DEX2OAT_OK)
                }
                val inliningDisabledDef = async {
                    daemon.isDex2OatInliningDisabled().getOrDefault(true)
                }
                val hyosStateDef = async {
                    val raw = daemon.getHyperOSRuntimeState().getOrDefault(IManagerService.HYOS_UNAVAILABLE)
                    if (raw == IManagerService.HYOS_READY && !hyperOsRuntimePresent()) {
                        IManagerService.HYOS_DISABLED
                    } else {
                        raw
                    }
                }
                StatusReads(
                    versionNameDef.await(),
                    commitDef.await(),
                    versionCodeDef.await(),
                    apiDef.await(),
                    sepolicyDef.await(),
                    systemServerDef.await(),
                    dex2oatDef.await(),
                    inliningDisabledDef.await(),
                    hyosStateDef.await(),
                )
            }

        val healthFailure = sepolicyResult.exceptionOrNull() ?: systemServerResult.exceptionOrNull()
        if (healthFailure != null && healthFailure !is CancellationException) {
            logW(
                "status: framework health read failed, defaulting to sepolicy/system_server " +
                    "not loaded",
                healthFailure,
            )
        }
        val sepolicy = sepolicyResult.getOrDefault(false)
        val systemServer = systemServerResult.getOrDefault(false)
        val hyosScopedApps =
            if (hyosState == IManagerService.HYOS_READY) {
              daemon.getHyperOSScopedAppCount().getOrDefault(-1)
            } else {
              -1
            }

        val issues = buildList {
            if (!sepolicy) add(HealthIssue.SepolicyNotLoaded)
            if (!systemServer) add(HealthIssue.SystemServerNotInjected)
            // The wrapper and the property are two routes to one end, not a pair: the daemon
            // deletes `dalvik.vm.dex2oat-flags` when it mounts the wrapper over dex2oat and sets
            // it when it unmounts, so either route suppresses the inlining. A wrapper that is not
            // OK therefore only costs anything when the property is not carrying the flag either.
            if (dex2oat != IManagerService.DEX2OAT_OK && !inliningDisabled) {
                add(HealthIssue.Dex2oatWrapperBroken)
            }
        }

        _status.value =
            FrameworkStatus(
                state = if (issues.isEmpty()) FrameworkState.Active else FrameworkState.Degraded,
                commit = commit,
                versionName = versionName,
                versionCode = versionCode,
                apiVersion = api,
                issues = issues,
                dex2oatWrapperState = dex2oat,
                hyosState = hyosState,
                hyosScopedApps = hyosScopedApps,
                sepolicyLoaded = sepolicy,
                systemServerInjected = systemServer,
            )

    }

    /**
     * Re-reads both framework switches from the daemon, and is meant to be called again.
     *
     * `ServiceLocator.service` does not emit a second time while one binder stays alive, so the
     * collect in `init` is a single shot: with no other caller, one dropped transaction pinned both
     * switches to their seeds — and the launcher prompt to "not asked yet" — for the life of this
     * ViewModel. [refreshPresence] is the other caller, and on a launch that already has a binder
     * the earlier one, since `init` calls it before it starts collecting; it puts the retry on
     * someone opening a screen that shows these rather than on a timer. A timer is the wrong shape
     * here anyway: the launcher-icon read costs the daemon a `settings get global` fork every time.
     *
     * A read that failed writes nothing at all. It is not an answer, and letting it fall back to a
     * default is how a switch read correctly on arrival ends up reporting the opposite after a
     * single refused transaction.
     */
    private suspend fun refreshToggles() {
        // Nothing to ask and nothing gained by asking: with no binder both reads fail without
        // leaving the process, and the log fills with unreadable-toggle warnings about a framework
        // that is simply not running.
        if (!daemon.isAlive) return
        daemon
            .isStatusNotificationEnabled()
            .onSuccess { enabled ->
                _statusNotification.value = enabled
                // The notification is one of the ways into the manager, so what the card offers
                // has to follow the same value the switch above it shows — and it is published
                // here, not at the end of this function, because the read below forks
                // `settings get global` in the daemon and waits for it. Those hundreds of
                // milliseconds used to be spent with the launcher prompt believing there was no
                // way back into an app the reader may well have opened from this very
                // notification. Moving it up is not the whole fix, which is why the seeds and
                // [ManagerPresence.notificationKnown] exist: when the binder arrives after this
                // ViewModel was built, the call that reaches here is the one in the `service`
                // collect, and it waits out refreshStatus's eight sequential round trips first.
                _presence.update {
                    it.copy(notificationEnabled = enabled, notificationKnown = true)
                }
            }
            .onFailure { e -> logW("status: notification toggle unread", e) }
        // Read rather than assumed: this one is a global system setting, so anything on the device
        // can have moved it since the manager last wrote it.
        daemon
            .isForcedLauncherIcons()
            .onSuccess { _hiddenIcon.value = it }
            .onFailure { e -> logW("status: launcher-icon toggle unread", e) }
    }

    fun setStatusNotification(enabled: Boolean) {
        viewModelScope.launch {
            daemon
                .setStatusNotificationEnabled(enabled)
                .onSuccess {
                    _statusNotification.value = enabled
                    // Known either way now, which matters when `enabled` is false: someone who
                    // turns the notification off on a parasitic install with nothing else pinned
                    // has just closed the last easy route back in, and that is precisely the case
                    // the prompt exists to catch.
                    _presence.update {
                        it.copy(notificationEnabled = enabled, notificationKnown = true)
                    }
                }
                .onFailure { e ->
                    logE("framework: setting the status notification to $enabled failed", e)
                }
        }
    }

    fun setForcedLauncherIcons(force: Boolean) {
        viewModelScope.launch {
            daemon.setForcedLauncherIcons(force).onSuccess {
                // Read back rather than assumed. The AIDL call returns nothing, and the daemon
                // applies it by running `settings put global`, which can fail without saying so —
                // so a transaction that arrived is not yet a setting that changed.
                _hiddenIcon.value = daemon.isForcedLauncherIcons().getOrDefault(force)
            }
        }
    }

    companion object {
        private data class StatusReads(
            val versionName: String?,
            val commit: String?,
            val versionCode: Long,
            val api: Int?,
            val sepolicyResult: Result<Boolean>,
            val systemServerResult: Result<Boolean>,
            val dex2oat: Int,
            val inliningDisabled: Boolean,
            val hyosState: Int,
        )

        val Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    HomeViewModel(ServiceLocator.daemon) as T
            }
    }
}
