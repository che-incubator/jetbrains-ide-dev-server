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

/**
 * Expands Devfile v2 substitution variables (https://devfile.io) in command
 * lines and working directories. machine-exec is a plain executor and does
 * not resolve variables, so the IDE must substitute them before dispatching.
 */
object DevfileSubstitutions {

    private val VARIABLE = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)\}""")

    fun expand(
        text: String,
        projectBasePath: String?,
        projectName: String?,
        env: Map<String, String> = System.getenv()
    ): String {
        if (text.isBlank()) {
            return text
        }

        val projectsRoot = env.nonBlank("PROJECTS_ROOT")
            ?: env.nonBlank("CHE_PROJECTS_ROOT")
            ?: "/projects"

        val projectSource = env.nonBlank("PROJECT_SOURCE")
            ?: projectBasePath?.nonBlank()
            ?: "$projectsRoot/${projectName ?: "project"}"

        val known = mapOf(
            "PROJECT_SOURCE" to projectSource,
            "PROJECTS_ROOT" to projectsRoot,
            "CHE_PROJECTS_ROOT" to projectsRoot,
        )

        return VARIABLE.replace(text) { match ->
            known[match.groupValues[1]]
                ?: env[match.groupValues[1]]
                ?: match.value
        }
    }

    private fun Map<String, String>.nonBlank(key: String): String? =
        this[key]?.nonBlank()

    private fun String.nonBlank(): String? =
        takeIf { it.isNotBlank() }
}
