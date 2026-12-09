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
 * Provides the settings editor UI for configuring an IntelliJ Devfile
 * Run Configuration.
 *
 * Displays editable fields for the Devfile command ID, command line,
 * component, and working directory.
 *
 * Loads values from an existing [DevfileRunConfiguration] when the editor
 * is opened and applies user modifications back to the configuration.
 */
class DevfileRunConfigurationEditor :
    SettingsEditor<RunConfiguration>() {

    private val commandId = JTextField()
    private val commandLine = JTextField()
    private val component = JTextField()
    private val workingDir = JTextField()

    /**
     * Creates and lays out the Devfile Run Configuration editor UI.
     *
     * Displays labeled input fields for the command ID, command line,
     * component, and working directory using a two-column grid layout.
     *
     * @return The Swing component containing the configuration editor fields.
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
     * Populates the editor fields from the supplied Run Configuration.
     *
     * Copies the command ID, command line, component, and working directory
     * from the [DevfileRunConfiguration] into their corresponding input fields.
     *
     * Does nothing if the supplied configuration is not a
     * [DevfileRunConfiguration].
     *
     * @param configuration The Run Configuration whose values should
     * be displayed in the editor.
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
     * Applies the values entered in the editor to the supplied Run Configuration.
     *
     * Copies the command ID, command line, component, and working directory
     * from the input fields into the corresponding configuration properties.
     * Leading and trailing whitespace is removed from the command ID and
     * component fields.
     *
     * Does nothing if the supplied configuration is not a
     * [DevfileRunConfiguration].
     *
     * @param configuration The Run Configuration to update with the editor values.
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
