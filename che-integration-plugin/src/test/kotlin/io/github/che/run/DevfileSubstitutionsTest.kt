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

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DevfileSubstitutionsTest {

    @Test
    fun `project source from environment wins`() {
        val env = mapOf(
            "PROJECT_SOURCE" to "/projects/sample",
            "PROJECTS_ROOT" to "/projects"
        )

        assertThat(DevfileSubstitutions.expand("cd \${PROJECT_SOURCE}", null, null, env))
            .isEqualTo("cd /projects/sample")
    }

    @Test
    fun `project source falls back to project base path`() {
        assertThat(
            DevfileSubstitutions.expand(
                "\${PROJECT_SOURCE}",
                projectBasePath = "/base/path",
                projectName = "name",
                env = emptyMap()
            )
        ).isEqualTo("/base/path")
    }

    @Test
    fun `project source falls back to projects root plus name`() {
        assertThat(
            DevfileSubstitutions.expand(
                "\${PROJECT_SOURCE}",
                projectBasePath = null,
                projectName = "sample",
                env = mapOf("PROJECTS_ROOT" to "/workspaces")
            )
        ).isEqualTo("/workspaces/sample")
    }

    @Test
    fun `che projects root and projects root are expanded`() {
        val env = mapOf("CHE_PROJECTS_ROOT" to "/che-projects")

        assertThat(DevfileSubstitutions.expand("\${CHE_PROJECTS_ROOT} / \${PROJECTS_ROOT}", null, null, env))
            .isEqualTo("/che-projects / /che-projects")
    }

    @Test
    fun `projects root defaults to slash projects`() {
        assertThat(DevfileSubstitutions.expand("\${PROJECTS_ROOT}", null, null, emptyMap()))
            .isEqualTo("/projects")
    }

    @Test
    fun `unknown variables fall back to environment`() {
        assertThat(DevfileSubstitutions.expand("\${HOME}", null, null, mapOf("HOME" to "/home/user")))
            .isEqualTo("/home/user")
    }

    @Test
    fun `unknown variables without environment are left untouched`() {
        assertThat(DevfileSubstitutions.expand("\${NO_SUCH_VAR}", null, null, emptyMap()))
            .isEqualTo("\${NO_SUCH_VAR}")
    }

    @Test
    fun `text without variables is unchanged`() {
        assertThat(DevfileSubstitutions.expand("npm run start", "/base", "name", emptyMap()))
            .isEqualTo("npm run start")
    }
}
