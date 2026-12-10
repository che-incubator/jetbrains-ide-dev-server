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

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import io.github.che.execution.DevfileConfigurationType
import io.github.che.execution.DevfileRunConfiguration

/**
 * Discovers Devfile commands and synchronizes them with IntelliJ Run Configurations.
 *
 * @property project Associated IntelliJ project.
 */
internal class DevfileCommandService(
    private val project: Project
) {

    /**
     * Discovers and synchronizes Devfile commands asynchronously.
     */
    fun refreshCommands() {
        thisLogger().info("Devfile refreshCommands() invoked")

        ApplicationManager.getApplication().executeOnPooledThread {
            val commands = try {
                discoverCommands()
            } catch (e: Exception) {
                thisLogger().warn(
                    "Failed to discover remote Devfile commands",
                    e
                )
                null
            } ?: return@executeOnPooledThread

            thisLogger().info(
                "Scheduling ${commands.size} Devfile commands for synchronization"
            )

            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) {
                    thisLogger().warn(
                        "Project is disposed; skipping Devfile configuration synchronization"
                    )
                    return@invokeLater
                }

                ApplicationManager.getApplication().runWriteAction {
                    synchronizeConfigurations(commands)
                }
            }
        }
    }

    /**
     * Retrieves and parses executable commands from the remote DevWorkspace Devfile.
     *
     * @return Discovered commands, or null if discovery fails.
     */
    private fun discoverCommands(): List<DevfileCommand>? {
        thisLogger().info("Starting Devfile command discovery")

        val workspaceName =
            DevWorkspaceUtils.getCurrentWorkspaceName()

        val namespace =
            DevWorkspaceUtils.getCurrentWorkspaceNamespace()

        thisLogger().info("Workspace name: $workspaceName")
        thisLogger().info("Workspace namespace: $namespace")

        if (workspaceName.isNullOrBlank() || namespace.isNullOrBlank()) {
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

        thisLogger().info("Kubernetes API client created successfully")

        val workspaceService = DevWorkspaceService(apiClient)

        val devfileContent =
            workspaceService.getDevfileContent(namespace, workspaceName)

        if (devfileContent.isNullOrBlank()) {
            thisLogger().warn(
                "Original Devfile content is unavailable for $namespace/$workspaceName"
            )
            return null
        }

        thisLogger().info(
            "Original Devfile retrieved successfully for $namespace/$workspaceName"
        )

        val commands = DevfileCommandParser.parse(devfileContent)

        thisLogger().info(
            "Discovered ${commands.size} Devfile commands: ${commands.map { it.id }}"
        )

        return commands
    }

    /**
     * Synchronizes auto-generated Run Configurations with discovered commands.
     *
     * @param commands Latest Devfile commands.
     */
    private fun synchronizeConfigurations(
        commands: List<DevfileCommand>
    ) {
        thisLogger().info("Starting Devfile Run Configuration synchronization")

        val runManager = RunManager.getInstance(project)

        val configurationType =
            ConfigurationTypeUtil.findConfigurationType(
                DevfileConfigurationType::class.java
            )

        val factory = configurationType.configurationFactories.firstOrNull()
            ?: run {
                thisLogger().error(
                    "No ConfigurationFactory found for Devfile configuration type"
                )
                return
            }

        val existingConfigurations = runManager.allSettings
            .mapNotNull { it.configuration as? DevfileRunConfiguration }
            .filter { it.autoGenerated }

        val existingById = existingConfigurations.associateBy {
            it.commandId
        }

        val currentIds = commands.map { it.id }.toSet()

        commands.forEach { command ->
            val existing = existingById[command.id]

            if (existing != null) {
                updateConfiguration(existing, command)

                thisLogger().info(
                    "Updated Devfile Run Configuration: ${command.id}"
                )
            } else {
                val settings = runManager.createConfiguration(
                    "Devfile: ${command.displayName}",
                    factory
                )

                val configuration =
                    settings.configuration as DevfileRunConfiguration

                updateConfiguration(configuration, command)

                runManager.addConfiguration(settings)

                thisLogger().info(
                    "Created Devfile Run Configuration: ${command.id}"
                )
            }
        }

        // Remove configurations for commands no longer present.
        existingConfigurations
            .filter { it.commandId !in currentIds }
            .forEach { stale ->
                val settings = runManager.allSettings.firstOrNull {
                    it.configuration === stale
                }

                if (settings != null) {
                    runManager.removeConfiguration(settings)

                    thisLogger().info(
                        "Removed stale Devfile Run Configuration: ${stale.commandId}"
                    )
                }
            }

        thisLogger().info(
            "Synchronized ${commands.size} remote Devfile Run Configurations"
        )
    }

    /**
     * Updates a Run Configuration with Devfile command properties.
     *
     * @param configuration Configuration to update.
     * @param command Source Devfile command.
     */
    private fun updateConfiguration(
        configuration: DevfileRunConfiguration,
        command: DevfileCommand
    ) {
        configuration.name = "Devfile: ${command.displayName}"
        configuration.commandId = command.id
        configuration.commandLine = command.commandLine
        configuration.component = command.component.orEmpty()
        configuration.workingDir = command.workingDir.orEmpty()
        configuration.autoGenerated = true
    }
}
