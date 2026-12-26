package com.looker.droidify.installer

import android.content.Context
import android.util.Log
import com.looker.droidify.data.model.PackageName
import com.looker.droidify.datastore.Settings
import com.looker.droidify.datastore.SettingsRepository
import com.looker.droidify.datastore.model.InstallerType
import com.looker.droidify.datastore.model.LegacyInstallerComponent
import com.looker.droidify.installer.installers.FallbackInstaller
import com.looker.droidify.installer.installers.Installer
import com.looker.droidify.installer.installers.LegacyInstaller
import com.looker.droidify.installer.installers.dhizuku.DhizukuInstaller
import com.looker.droidify.installer.installers.root.RootInstaller
import com.looker.droidify.installer.installers.session.SessionInstaller
import com.looker.droidify.installer.installers.shizuku.ShizukuInstaller
import com.looker.droidify.installer.model.InstallItem
import com.looker.droidify.installer.model.InstallState
import com.looker.droidify.utility.common.extension.addAndCompute
import com.looker.droidify.utility.common.extension.filter
import com.looker.droidify.utility.common.extension.notificationManager
import com.looker.droidify.utility.common.extension.updateAsMutable
import com.looker.droidify.utility.notifications.createInstallNotification
import com.looker.droidify.utility.notifications.installNotification
import com.looker.droidify.utility.notifications.removeInstallNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class InstallManager(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
) {

    private val installItems = Channel<InstallItem>()
    private val uninstallItems = Channel<PackageName>()

    val state = MutableStateFlow<Map<PackageName, InstallState>>(emptyMap())

    // Cached installer for the current preference. Dhizuku holds a persistent privileged binding that
    // must survive across a whole install queue, so the instance is reused (and closed only when the
    // preference changes) instead of being recreated per item.
    private var cachedInstaller: Triple<InstallerType, LegacyInstallerComponent?, Installer>? = null

    private val lock = Mutex()

    // The single install currently being processed (installs run one at a time), and a flag set by
    // [restartInstall] to re-run that same item in place instead of advancing to the next one.
    @Volatile
    private var activeInstall: Pair<String, Job>? = null

    @Volatile
    private var restartRequested = false
    private val notificationManager by lazy { context.notificationManager }

    suspend operator fun invoke() = coroutineScope {
        installer()
        uninstaller()
    }

    fun close() {
        uninstallItems.close()
        installItems.close()
    }

    suspend infix fun install(installItem: InstallItem) {
        installItems.send(installItem)
    }

    suspend infix fun uninstall(packageName: PackageName) {
        uninstallItems.send(packageName)
    }

    infix fun remove(packageName: PackageName) {
        updateState { remove(packageName) }
    }

    infix fun setFailed(packageName: PackageName) {
        updateState { put(packageName, InstallState.Failed) }
    }

    /**
     * Kills the in-flight install for [packageName] (if it is the one running) and re-runs it in
     * place — used by the UI "restart installer" action for interactive installers whose
     * confirmation popup was missed or abandoned. Never advances the queue to the next app.
     */
    fun restartInstall(packageName: PackageName) {
        val active = activeInstall ?: return
        if (active.first == packageName.name) {
            restartRequested = true
            active.second.cancel()
        }
    }

    private fun CoroutineScope.installer() = launch {
        val currentQueue = mutableSetOf<String>()
        installItems.filter { item ->
            currentQueue.addAndCompute(item.packageName.name) { isAdded ->
                if (isAdded) {
                    updateState { put(item.packageName, InstallState.Pending) }
                }
            }
        }.consumeEach { item ->
            if (state.value.containsKey(item.packageName)) {
                notificationManager?.installNotification(
                    packageName = item.packageName.name,
                    notification = context.createInstallNotification(
                        appName = item.appName,
                        state = InstallState.Installing,
                    ),
                )
                val settings = settingsRepository.getInitial()
                val installer = currentInstaller(settings)

                // restartInstall() cancels the in-flight attempt and we re-run THIS item in place, so
                // a restart never advances the queue to the next app.
                var result: InstallState
                do {
                    restartRequested = false
                    updateState { put(item.packageName, InstallState.Installing) }
                    var attempt: InstallState = InstallState.Failed
                    // A persistent installer (Dhizuku) holds one privileged binding for the whole
                    // queue; closing it per-item (use{}) unbinds and races the server killing the
                    // service. Every other installer keeps the close-per-item behaviour.
                    val job = launch {
                        attempt = try {
                            withContext(Dispatchers.IO) {
                                if (installer.keepAliveAcrossQueue) {
                                    installer.install(item)
                                } else {
                                    installer.use { it.install(item) }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(
                                "InstallManager",
                                "Install failed for ${item.packageName.name}",
                                e,
                            )
                            InstallState.Failed
                        }
                    }
                    activeInstall = item.packageName.name to job
                    job.join()
                    activeInstall = null
                    result = if (job.isCancelled) InstallState.Failed else attempt
                } while (restartRequested)
                notificationManager?.removeInstallNotification(item.packageName.name)
                updateState { put(item.packageName, result) }
                currentQueue.remove(item.packageName.name)
            }
        }
    }

    private fun CoroutineScope.uninstaller() = launch {
        uninstallItems.consumeEach {
            try {
                val settings = settingsRepository.getInitial()
                withContext(Dispatchers.IO) { currentInstaller(settings).uninstall(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(
                    "InstallManager",
                    "Uninstall failed for ${it.name}",
                    e,
                )
            }
        }
    }

    private suspend fun currentInstaller(settings: Settings): Installer {
        val type = settings.installerType
        val legacyComponent = settings.legacyInstallerComponent
        return lock.withLock {
            cachedInstaller?.let { (cachedType, cachedLegacy, installer) ->
                if (cachedType == type && (type != InstallerType.LEGACY || cachedLegacy == legacyComponent)) {
                    return@withLock installer
                }
                installer.close()
            }
            val installer = when (type) {
                InstallerType.LEGACY -> LegacyInstaller(context, legacyComponent)
                InstallerType.SESSION -> SessionInstaller(context)
                InstallerType.SHIZUKU ->
                    FallbackInstaller(context, ShizukuInstaller(context), SessionInstaller(context))
                InstallerType.ROOT -> RootInstaller(context)
                InstallerType.DHIZUKU ->
                    FallbackInstaller(context, DhizukuInstaller(context), SessionInstaller(context))
            }
            cachedInstaller = Triple(type, legacyComponent, installer)
            installer
        }
    }

    private inline fun updateState(block: MutableMap<PackageName, InstallState>.() -> Unit) {
        state.update { it.updateAsMutable(block) }
    }
}
