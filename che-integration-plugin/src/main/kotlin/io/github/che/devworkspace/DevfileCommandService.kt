/*
 * Copyright (c) 2026 Red Hat, Inc.
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   Red Hat, Inc. - initial API and implementation
 */
package io.github.che.devworkspace

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
internal class DevfileCommandService(
    private val project: Project,
    private val scope: CoroutineScope
) {

    private companion object {
        /** The notification group registered in plugin.xml for workspace operations. */
        private const val NOTIFICATION_GROUP = "io.github.che.restart"
        private const val DISCOVERY_FAILURE_TITLE = "Devfile commands unavailable"
    }

    private val synchronizer = DevfileRunConfigurationSynchronizer(project)

    /**
     * The in-flight refresh, if any. A new refresh cancels the previous one
     * before it starts, so that two synchronizations cannot race on the same
     * RunManager.
     */
    private val refreshJob = AtomicReference<Job?>(null)

    /**
     * Set once the discovery failure has been reported to the user, so that a
     * workspace that keeps failing does not produce a notification on every
     * refresh.
     */
    private val discoveryFailureReported = AtomicBoolean(false)

    /**
     * Discovers the remote Devfile commands and synchronizes them with the
     * IntelliJ Run Configurations.
     *
     * The new refresh coroutine starts only after the previous one has been
     * cancelled (cancel-then-start). Cancellation is cooperative, so launching
     * first would let a stale refresh observe the cancellation only after it
     * has applied its own, older command set; cancelling first guarantees that
     * the refresh which last started is also the one that applies last.
     *
     * Discovery runs on [Dispatchers.IO]; the synchronization itself is
     * dispatched to the EDT under a write action by
     * [DevfileRunConfigurationSynchronizer], because RunManager must be
     * mutated there. The coroutine belongs to the project service scope, so
     * it is cancelled when the project is closed or the plugin is unloaded.
     */
    fun refreshCommands() {
        thisLogger().info("Devfile refreshCommands() invoked")

        val job = scope.launch(start = CoroutineStart.LAZY) {
            refresh()
        }

        refreshJob.getAndSet(job)?.cancel()
        job.start()
    }

    private suspend fun refresh() {
        val commands = try {
            withContext(Dispatchers.IO) {
                discoverCommands()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn(
                "Failed to discover remote Devfile commands",
                e
            )
            reportDiscoveryFailure(e)
            null
        }
            ?: return

        synchronizer.synchronize(commands)
    }

    /**
     * Surfaces a discovery failure to the user, once per project. The message
     * of [error] already carries the user-actionable wording produced by
     * [DevWorkspaceApi] for 403/404/409/422 responses.
     */
    private fun reportDiscoveryFailure(error: Exception) {
        if (!discoveryFailureReported.compareAndSet(false, true)) {
            return
        }

        val detail = error.message ?: error.javaClass.simpleName

        ApplicationManager.getApplication().invokeLater {
            showDiscoveryFailure(detail)
        }
    }

    /**
     * Shows the discovery failure balloon; the platform notification API must
     * run on the EDT, failures to show it are logged but never propagated.
     */
    private fun showDiscoveryFailure(detail: String) {
        if (project.isDisposed) {
            return
        }

        val notification = runCatching {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    DISCOVERY_FAILURE_TITLE,
                    detail,
                    NotificationType.WARNING
                )
        }.onFailure {
            thisLogger().debug(
                "Could not show the Devfile discovery notification",
                it
            )
        }.getOrNull()

        notification?.notify(project)
    }

    /**
     * Discovers commands from the original Devfile annotation
     * of the current remote DevWorkspace.
     *
     * Returns null when discovery fails.
     * Returns an empty list when discovery succeeds but no exec
     * commands are present.
     */
    private fun discoverCommands(): List<DevfileCommand>? {
        thisLogger().info("Starting Devfile command discovery")

        val workspaceName = DevWorkspaceUtils.getCurrentWorkspaceName()
        thisLogger().info("Workspace name: $workspaceName")
        val namespace = DevWorkspaceUtils.getCurrentWorkspaceNamespace()
        thisLogger().info("Workspace namespace: $namespace")

        if (workspaceName.isNullOrBlank()
            || namespace.isNullOrBlank()) {
            thisLogger().warn(
                "Cannot discover Devfile commands: workspace name or namespace is missing"
            )
            return null
        }

        val apiClient = DevWorkspaceUtils.createApiClient()
        if (apiClient == null) {
            thisLogger().warn(
                "Cannot discover Devfile commands: Kubernetes API client is unavailable"
            )
            return null
        }

        val workspaceService = DevWorkspaceService(apiClient)
        val devfileContent = workspaceService.getDevfileContent(namespace, workspaceName)

        if (devfileContent.isNullOrBlank()) {
            thisLogger().warn(
                "Original Devfile content is unavailable for $namespace/$workspaceName"
            )
            return null
        }

        val commands = DevfileCommandParser.parse(devfileContent)

        thisLogger().info(
            "Discovered ${commands.size} Devfile commands: ${commands.map { it.id }}"
        )

        return commands
    }
}
