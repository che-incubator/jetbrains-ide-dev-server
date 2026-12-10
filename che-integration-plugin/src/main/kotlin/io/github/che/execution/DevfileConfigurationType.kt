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
 * IntelliJ Run Configuration type for Devfile commands.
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

    override fun getConfigurationFactories(): Array<ConfigurationFactory> {
        return super.getConfigurationFactories()
    }

    companion object {
        const val ID = "io.github.che.DevfileConfiguration"
        const val FACTORY_ID = "io.github.che.DevfileConfigurationFactory"
    }
}

/**
 * Creates IntelliJ Run Configurations for Devfile commands.
 */
private class DevfileConfigurationFactory(
    type: ConfigurationType
) : ConfigurationFactory(type) {

    override fun getId(): String =
        DevfileConfigurationType.FACTORY_ID

    override fun getName(): String = "Devfile"

    /**
     * Creates the default Devfile Run Configuration template.
     *
     * @param project Associated IntelliJ project.
     * @return New Devfile Run Configuration.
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

    override fun isApplicable(project: Project): Boolean = true
}
