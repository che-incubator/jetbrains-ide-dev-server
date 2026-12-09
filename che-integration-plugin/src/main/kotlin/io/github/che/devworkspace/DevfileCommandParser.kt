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

/**
 * Parses Devfile content and extracts executable commands that can be used
 * as IntelliJ run configurations.
 *
 * Commands that do not contain the required information are skipped.
 */
internal object DevfileCommandParser {

    /**
     * Parses the provided Devfile content and returns all valid executable commands.
     *
     * @param content The raw Devfile content.
     * @return A list of successfully parsed [DevfileCommand] instances.
     */
    fun parse(content: String): List<DevfileCommand> {
        val template = DevfileTemplate.parse(content)

        return template.getCommands().mapNotNull { command ->
            parseExecCommand(command)
        }
    }

    /**
     * Parses a Devfile command map into a [DevfileCommand] if it defines
     * a valid executable command.
     *
     * A command is skipped if it has no valid ID, does not contain an `exec`
     * section, or has a blank or missing `commandLine`.
     *
     * @param command The Devfile command represented as a key-value map.
     * @return The parsed [DevfileCommand], or `null` if the command is invalid
     *         or does not define an executable command.
     */
    fun parseExecCommand(
        command: Map<String, Any?>
    ): DevfileCommand? {
        val id = command["id"] as? String

        if (id.isNullOrBlank()) {
            thisLogger().warn("Skipping Devfile command without an id")
            return null
        }

        val exec = command["exec"] as? Map<*, *> ?: return null

        val label = exec["label"] as? String
        val commandLine = exec["commandLine"] as? String

        if (commandLine.isNullOrBlank()) {
            thisLogger().warn(
                "Skipping Devfile command '$id' without commandLine"
            )
            return null
        }

        return DevfileCommand(
            id = id,
            label = label,
            commandLine = commandLine,
            component = exec["component"] as? String,
            workingDir = exec["workingDir"] as? String
        )
    }
}
