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

package io.github.che.run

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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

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

    private val patterns = listOf(
        Regex("""(?i)\b(?:port|listening on port)\s*[:=]?\s*(\d{2,5})\b"""),
        Regex(
            """(?i)\blistening\s+(?:on|at)\s+https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0):(\d{2,5})"""
        )
    )

    private val conflictPatterns = listOf(
        Regex(
            """(?i)\bport\s+(\d{2,5})\b.{0,80}\b(?:already\s+in\s+use|in\s+use|EADDRINUSE)\b"""
        ),
        Regex(
            """(?i)\b(?:EADDRINUSE|address\s+already\s+in\s+use)\b.{0,80}?(?::+)?(\d{2,5})\b"""
        )
    )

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

                            if (showNotification(port)) {
                                detectedPorts.add(port)

                                thisLogger().info(
                                    "Port notification displayed for $port"
                                )

                                return@execute
                            }

                            thisLogger().info(
                                "Endpoint not ready for port $port. " +
                                        "Retry ${attempt + 1}/10"
                            )

                            Thread.sleep(2000)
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

        app.invokeAndWait(
            {
                if (
                    project.isDisposed ||
                    port in conflictedPorts
                ) {
                    return@invokeAndWait
                }

                val notification =
                    NotificationGroupManager.getInstance()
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
            },
            ModalityState.any()
        )

        return true
    }

    fun dispose() {
        executor.shutdownNow()

        detectedPorts.clear()
        pendingPorts.clear()
        conflictedPorts.clear()
    }

    fun clearAllPorts() {
        detectedPorts.clear()
        pendingPorts.clear()
        conflictedPorts.clear()

        notifications.values.forEach { it.expire() }
        notifications.clear()

        thisLogger().info("Cleared all application ports")
    }
}
