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

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DevfileCommandParserTest {

    @Test
    fun `#parse reads an exec command with all its fields`() {
        val content = devfile(
            """
            - id: build
              exec:
                label: Build the project
                component: tooling
                commandLine: mvn install
                workingDir: /projects/sample
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).containsExactly(
            DevfileCommand(
                id = "build",
                label = "Build the project",
                commandLine = "mvn install",
                component = "tooling",
                workingDir = "/projects/sample"
            )
        )
    }

    @Test
    fun `#parse leaves the optional exec fields null when they are absent`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: tooling
                commandLine: mvn install
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).containsExactly(
            DevfileCommand(
                id = "build",
                label = null,
                commandLine = "mvn install",
                component = "tooling",
                workingDir = null
            )
        )
    }

    @Test
    fun `#parse skips an exec command without a component`() {
        val content = devfile(
            """
            - id: build
              exec:
                commandLine: mvn install
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips an exec command with a blank component`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: "   "
                commandLine: mvn install
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command without an id`() {
        val content = devfile(
            """
            - exec:
                component: tooling
                commandLine: mvn install
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command whose id is not a string`() {
        val content = devfile(
            """
            - id: 123
              exec:
                component: tooling
                commandLine: mvn install
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command without a commandLine`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: tooling
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command with a blank commandLine`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: tooling
                commandLine: "   "
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command whose commandLine is not a string`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: tooling
                commandLine: 123
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse skips a command without an exec section`() {
        val content = devfile(
            """
            - id: build-and-test
              composite:
                commands:
                  - build
                  - test
                parallel: true
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse returns only the valid commands in order`() {
        val content = devfile(
            """
            - id: build
              exec:
                component: tooling
                commandLine: mvn install
            - exec:
                component: tooling
                commandLine: mvn verify
            - id: build-and-test
              composite:
                commands:
                  - build
            - id: test
              exec:
                label: Run the tests
                component: tooling
                commandLine: mvn test
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).containsExactly(
            DevfileCommand(
                id = "build",
                label = null,
                commandLine = "mvn install",
                component = "tooling",
                workingDir = null
            ),
            DevfileCommand(
                id = "test",
                label = "Run the tests",
                commandLine = "mvn test",
                component = "tooling",
                workingDir = null
            )
        )
    }

    @Test
    fun `#parse returns no commands when the devfile defines none`() {
        val content = devfile()

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    @Test
    fun `#parse ignores a command that is not a mapping`() {
        val content = devfile(
            """
            - just-a-string
            """
        )

        val commands = DevfileCommandParser.parse(content)

        assertThat(commands).isEmpty()
    }

    /**
     * Wraps the given command entries in the devfile boilerplate they need
     * to pass [DevfileTemplate.parse]: a schema version, metadata and a
     * container component.
     */
    private fun devfile(vararg commandBlocks: String): String =
        buildString {
            append(
                """
                schemaVersion: 2.2.0
                metadata:
                  name: my-workspace
                components:
                  - name: tooling
                    container:
                      image: new-image
                commands:
                """.trimIndent()
            )
            commandBlocks.forEach { block ->
                append('\n')
                append(block.trimIndent().prependIndent("  "))
            }
        }
}
