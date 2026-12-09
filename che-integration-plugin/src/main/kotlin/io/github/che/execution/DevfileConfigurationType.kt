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

import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.icons.AllIcons

/**
 * Defines the IntelliJ Run Configuration type for executing commands
 * declared in an Eclipse Che Devfile.
 *
 * Registers [DevfileConfigurationFactory] to create Devfile-based
 * run configurations in the IDE.
 */
class DevfileConfigurationType : ConfigurationTypeBase(
    ID,
    "Devfile",
    "Run commands defined in the Devfile",
    NotNullLazyValue.createValue { AllIcons.Nodes.Console }
) {

    init {
        addFactory(DevfileConfigurationFactory(this))
    }

    /**
     * Returns the configuration factories registered for this configuration type.
     *
     * @return An array of [ConfigurationFactory] instances.
     */
    override fun getConfigurationFactories(): Array<ConfigurationFactory> {
        return super.getConfigurationFactories()
    }

    companion object {
        const val ID = "io.github.che.DevfileConfiguration"
        const val FACTORY_ID = "io.github.che.DevfileConfigurationFactory"
    }
}

/**
 * Factory responsible for creating Devfile Run Configuration instances.
 *
 * Provides the default template configuration used by IntelliJ when
 * creating a new Devfile Run Configuration.
 *
 * @property type The configuration type associated with this factory.
 */
private class DevfileConfigurationFactory(
    type: ConfigurationType
) : ConfigurationFactory(type) {

    /**
     * Returns the unique identifier of this configuration factory.
     *
     * @return The factory identifier defined by [DevfileConfigurationType.FACTORY_ID].
     */
    override fun getId(): String =
        DevfileConfigurationType.FACTORY_ID

    /**
     * Returns the display name of this configuration factory.
     *
     * @return The name displayed by IntelliJ for this factory.
     */
    override fun getName(): String = "Devfile"

    /**
     * Creates the default template configuration for Devfile commands.
     *
     * IntelliJ uses this template when a user creates a new Devfile
     * Run Configuration.
     *
     * @param project The IntelliJ project associated with the configuration.
     * @return A new [DevfileRunConfiguration] template instance.
     */
    override fun createTemplateConfiguration(
        project: Project
    ): RunConfiguration {
        return DevfileRunConfiguration(
            project,
            this,
            "Devfile command"
        )
    }

    /**
     * Determines whether this configuration factory is applicable
     * to the specified project.
     *
     * @param project The IntelliJ project to check.
     * @return Always `true`, indicating that Devfile configurations
     * are available for all projects.
     */
    override fun isApplicable(project: Project): Boolean = true
}
