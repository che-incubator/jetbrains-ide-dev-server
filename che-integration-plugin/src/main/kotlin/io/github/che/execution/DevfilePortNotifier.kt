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
package io.github.che.execution

import com.intellij.ide.BrowserUtil
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import io.github.che.devworkspace.DevWorkspaceEndpointProvider
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Detects application ports from process output and notifies users when
 * corresponding public DevWorkspace endpoints become available.
 *
 * Monitors command output for listening ports and port conflicts, resolves
 * matching public endpoint URLs, and displays IntelliJ notifications with
 * an action to open the endpoint in a browser.
 *
 * Port notifications are processed asynchronously with retries to allow
 * application endpoints and OpenShift Routes time to become available.
 *
 * @property project IntelliJ project associated with the running Devfile command.
 * @property component Devfile component whose endpoints are being monitored.
 * @property endpointProvider Provider responsible for retrieving DevWorkspace
 * endpoints and resolving their public URLs.
 */
class DevfilePortNotifier(
    private val project: Project,
    private val component: String,
    private val endpointProvider: DevWorkspaceEndpointProvider
) {

    private val detectedPorts = ConcurrentHashMap.newKeySet<Int>()
    private val pendingPorts = ConcurrentHashMap.newKeySet<Int>()
    private val conflictedPorts = ConcurrentHashMap.newKeySet<Int>()
    private val executor = Executors.newSingleThreadExecutor()
    private val notifications = ConcurrentHashMap<Int, Notification>()

    private enum class PortExposure {
        PUBLIC,
        PRIVATE,
        UNKNOWN
    }

    /**
     * Regular expressions used to detect application listening ports in process output.
     *
     * Supports messages containing explicit port declarations and localhost,
     * loopback, or wildcard-address listening URLs.
     */
    private val patterns = listOf(
        Regex("""(?i)\bport\s*[:=]?\s*(\d{2,5})\b"""),
        Regex("""(?i)\blistening\s+(?:on|at)\s+https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0):(\d{2,5})""")
    )

    /**
     * Regular expressions used to identify port binding conflicts.
     *
     * Detects common error messages indicating that a port is already in use,
     * including Node.js `EADDRINUSE` errors.
     */
    private val conflictPatterns = listOf(
        Regex(
            """(?i)\bport\s+(\d{2,5})\b.{0,80}\b(?:already\s+in\s+use|in\s+use|EADDRINUSE)\b"""
        ),
        Regex(
            """(?i)\b(?:EADDRINUSE|address\s+already\s+in\s+use)\b.{0,80}?(?::+)?(\d{2,5})\b"""
        )
    )

    /**
     * Processes command output to detect application ports and port conflicts.
     *
     * Port conflicts are processed before normal port detection to prevent
     * notifications from being displayed for ports that are already in use.
     *
     * Newly detected ports are submitted to the background executor for
     * endpoint resolution and notification processing. Duplicate, pending,
     * and conflicted ports are ignored.
     *
     * @param output Text received from the running process, typically stdout
     * or stderr.
     */
    fun accept(output: String) {
        if (output.isBlank()) return

        // Process port conflicts before normal port detection.
        for (pattern in conflictPatterns) {
            for (match in pattern.findAll(output)) {
                val port = match.groupValues[1].toIntOrNull()
                    ?: continue

                if (port in 1..65535) {
                    conflictedPorts.add(port)

                    thisLogger().warn(
                        "Port $port is already in use. Suppressing notification."
                    )
                }
            }
        }

        // Detect application ports.
        for (pattern in patterns) {
            for (match in pattern.findAll(output)) {
                val port = match.groupValues[1].toIntOrNull()
                    ?: continue

                if (port !in 1..65535) continue
                if (port in conflictedPorts) continue
                if (port in detectedPorts) continue
                if (port in pendingPorts) continue

                if (isPrivatePort(port)) {
                    thisLogger().info("Skipping notification for private port $port")
                    continue
                }

                if (!pendingPorts.add(port)) continue

                thisLogger().info("Detected application port: $port")

                executor.execute {
                    try {
                        // Allow immediate bind errors to arrive first.
                        Thread.sleep(750)

                        repeat(10) { attempt ->
                            if (
                                port in conflictedPorts ||
                                port in detectedPorts
                            ) {
                                return@execute
                            }

                            if (isPrivatePort(port)) {
                                thisLogger().info(
                                    "Skipping notification for private port $port"
                                )
                                return@execute
                            }

                            if (showNotification(port)) {
                                detectedPorts.add(port)

                                thisLogger().info(
                                    "Port notification displayed for $port"
                                )
                                return@execute
                            }

                            thisLogger().info(
                                "Endpoint not ready for port $port. Retry ${attempt + 1}/10"
                            )

                            if (attempt < 9) {
                                Thread.sleep(2000)
                            }
                        }

                        thisLogger().warn(
                            "Unable to display notification for port $port"
                        )
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (t: Throwable) {
                        thisLogger().error(
                            "Port notification processing failed for $port",
                            t
                        )
                    } finally {
                        pendingPorts.remove(port)
                    }
                }
            }
        }
    }

    private fun isPrivatePort(port: Int): Boolean {
        return getPortExposure(port) == PortExposure.PRIVATE
    }

    private fun getPortExposure(port: Int): PortExposure {
        return try {
            val endpoint = endpointProvider.getEndpoints()
                .firstOrNull { it.targetPort == port }
                ?: return PortExposure.UNKNOWN

            if (endpoint.exposure.equals("public", ignoreCase = true)) {
                PortExposure.PUBLIC
            } else {
                PortExposure.PRIVATE
            }
        } catch (t: Exception) {
            thisLogger().warn(
                "Unable to determine endpoint exposure for port $port",
                t
            )
            PortExposure.UNKNOWN
        }
    }

    /**
     * Resolves the public endpoint associated with the specified port and
     * displays an IntelliJ notification when the endpoint is available.
     *
     * Retrieves the DevWorkspace endpoints and selects the endpoint matching
     * the requested target port. Only public endpoints without a configured
     * preview path are eligible for notifications.
     *
     * Uses the endpoint's existing URL when available; otherwise, resolves
     * the public URL through the corresponding OpenShift Route.
     *
     * The notification provides an action to open the resolved URL in a browser.
     *
     * @param port Application port detected in the process output.
     * @return `true` if the notification was submitted successfully,
     * or `false` if the endpoint is unavailable, ineligible, conflicted,
     * or the project/application is disposed.
     */
    private fun showNotification(port: Int): Boolean {
        val endpoints = try {
            endpointProvider.getEndpoints()
        } catch (t: Throwable) {
            thisLogger().error(
                "Failed to retrieve DevWorkspace endpoints",
                t
            )
            return false
        }

        val endpoint = endpoints.firstOrNull {
            it.targetPort == port
        } ?: return false

        // Match VS Code's public endpoint filtering.
        if (!endpoint.exposure.equals("public", ignoreCase = true)) {
            return false
        }

        // VS Code skips endpoints with a preview path.
        if (!endpoint.path.isNullOrBlank()) {
            return false
        }

        if (port in conflictedPorts) return false

        val url = endpoint.url
            ?.takeIf { it.isNotBlank() }
            ?: try {
                endpointProvider.getEndpointUrl(
                    component = component,
                    targetPort = port,
                    endpointName = endpoint.name,
                    protocol = endpoint.protocol
                )
            } catch (t: Throwable) {
                thisLogger().error(
                    "Failed to resolve OpenShift Route for port $port",
                    t
                )
                null
            }
            ?: return false

        if (port in conflictedPorts) return false

        val app = ApplicationManager.getApplication()

        if (app.isDisposed || project.isDisposed) {
            return false
        }

        val notificationShown = AtomicBoolean(false)

        val notificationTask = Runnable {
            if (project.isDisposed || port in conflictedPorts) {
                return@Runnable
            }

            val notification = NotificationGroupManager
                .getInstance()
                .getNotificationGroup("io.github.che.port")
                .createNotification(
                    "Process ${endpoint.name} is now listening on port $port. Open it?",
                    NotificationType.INFORMATION
                )

            notification.addAction(
                NotificationAction.createSimpleExpiring("Open in new tab") {
                    BrowserUtil.browse(url)
                }
            )

            notifications.put(port, notification)?.expire()

            notification.notify(project)

            notificationShown.set(true)

            thisLogger().info(
                "Port notification submitted: port=$port, url=$url"
            )
        }

        app.invokeAndWait(
            notificationTask,
            ModalityState.any()
        )

        return notificationShown.get()
    }

    /**
     * Stops background port notification processing and clears tracked ports
     * and active notifications.
     *
     * Interrupts pending executor tasks before delegating cleanup to
     * [clearAllPorts].
     */
    fun dispose() {
        executor.shutdownNow()
        clearAllPorts()
    }

    /**
     * Clears all tracked application ports and expires active notifications.
     *
     * Resets the detected, pending, and conflicted port collections and
     * removes all stored notifications.
     */
    fun clearAllPorts() {
        detectedPorts.clear()
        pendingPorts.clear()
        conflictedPorts.clear()

        notifications.values.forEach { it.expire() }
        notifications.clear()

        thisLogger().info("Cleared all application ports")
    }
}
