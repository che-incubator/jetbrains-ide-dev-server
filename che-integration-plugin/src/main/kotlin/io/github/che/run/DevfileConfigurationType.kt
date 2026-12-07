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

import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.icons.AllIcons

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

private class DevfileConfigurationFactory(
    type: ConfigurationType
) : ConfigurationFactory(type) {

    override fun getId(): String =
        DevfileConfigurationType.FACTORY_ID

    override fun getName(): String = "Devfile"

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
