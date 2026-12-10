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
 * Parses Devfile content into executable commands.
 */
internal object DevfileCommandParser {

    /**
     * Parses Devfile content and returns valid executable commands.
     *
     * @param content Raw Devfile content.
     * @return Parsed Devfile commands.
     */
    fun parse(content: String): List<DevfileCommand> {
        val template = DevfileTemplate.parse(content)

        return template.getCommands().mapNotNull { command ->
            parseExecCommand(command)
        }
    }

    /**
     * Parses a Devfile command map.
     *
     * @param command Devfile command definition.
     * @return Parsed command, or null if invalid.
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
