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

import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.options.SettingsEditor
import java.awt.GridLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Settings editor for Devfile Run Configurations.
 */
class DevfileRunConfigurationEditor :
    SettingsEditor<RunConfiguration>() {

    private val commandId = JTextField()
    private val commandLine = JTextField()
    private val component = JTextField()
    private val workingDir = JTextField()

    /**
     * Creates the configuration editor UI.
     *
     * @return Swing component containing the editor fields.
     */
    override fun createEditor(): JComponent =
        JPanel(GridLayout(0, 2, 8, 8)).apply {
            add(JLabel("Command ID:"))
            add(commandId)
            add(JLabel("Command line:"))
            add(commandLine)
            add(JLabel("Component:"))
            add(component)
            add(JLabel("Working directory:"))
            add(workingDir)
        }

    /**
     * Loads configuration values into the editor fields.
     *
     * @param configuration Configuration to load.
     */
    override fun resetEditorFrom(configuration: RunConfiguration) {
        val devfileConfiguration =
            configuration as? DevfileRunConfiguration
                ?: return

        commandId.text = devfileConfiguration.commandId
        commandLine.text = devfileConfiguration.commandLine
        component.text = devfileConfiguration.component
        workingDir.text = devfileConfiguration.workingDir
    }

    /**
     * Applies editor values to the configuration.
     *
     * @param configuration Configuration to update.
     */
    override fun applyEditorTo(configuration: RunConfiguration) {
        val devfileConfiguration =
            configuration as? DevfileRunConfiguration
                ?: return

        devfileConfiguration.commandId = commandId.text.trim()
        devfileConfiguration.commandLine = commandLine.text
        devfileConfiguration.component = component.text.trim()
        devfileConfiguration.workingDir = workingDir.text
    }
}
