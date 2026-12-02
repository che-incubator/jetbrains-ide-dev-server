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

import com.intellij.openapi.diagnostic.thisLogger

internal object DevfileCommandParser {

    fun parse(content: String): List<DevfileCommand> {
        val template = DevfileTemplate.parse(content)

        return template.getCommands().mapNotNull { command ->
            parseExecCommand(command)
        }
    }

    private fun parseExecCommand(
        command: Map<String, Any?>
    ): DevfileCommand? {
        val id = command["id"] as? String

        if (id.isNullOrBlank()) {
            thisLogger().warn("Skipping Devfile command without an id")
            return null
        }

        val exec = command["exec"] as? Map<*, *> ?: run {
            thisLogger().warn(
                "Skipping Devfile command '$id' of unsupported type " +
                    "'${unsupportedType(command)}'"
            )
            return null
        }

        val label = exec["label"] as? String
        val commandLine = exec["commandLine"] as? String

        if (commandLine.isNullOrBlank()) {
            thisLogger().warn(
                "Skipping Devfile command '$id' without commandLine"
            )
            return null
        }

        // The Devfile 2.2.0 schema requires 'component' on exec commands;
        // a command without one would only fail later, at run time.
        val component = exec["component"] as? String

        if (component.isNullOrBlank()) {
            thisLogger().warn(
                "Skipping Devfile command '$id' without a component"
            )
            return null
        }

        return DevfileCommand(
            id = id,
            label = label,
            commandLine = commandLine,
            component = component,
            workingDir = exec["workingDir"] as? String
        )
    }

    /**
     * Names the type of a command that has no exec section, e.g. 'composite'
     * or 'apply', so that the log says what was dropped.
     */
    private fun unsupportedType(command: Map<String, Any?>): String =
        command.keys.firstOrNull { it != "id" && it != "attributes" }
            ?: "unknown"
}
