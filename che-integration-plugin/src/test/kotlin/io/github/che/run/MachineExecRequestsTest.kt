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

import io.github.che.Json
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class MachineExecRequestsTest {

    @Test
    fun `default port is 3333`() {
        assertThat(MachineExecRequests.port(emptyMap()))
            .isEqualTo("3333")
    }

    @Test
    fun `environment overrides the default port`() {
        assertThat(
            MachineExecRequests.port(mapOf(MachineExecRequests.PORT_ENV to "4444"))
        ).isEqualTo("4444")
    }

    @Test
    fun `blank environment port falls back to the default`() {
        assertThat(
            MachineExecRequests.port(mapOf(MachineExecRequests.PORT_ENV to " "))
        ).isEqualTo("3333")
    }

    @Test
    fun `surrounding whitespace in the port is ignored`() {
        assertThat(
            MachineExecRequests.port(
                mapOf(MachineExecRequests.PORT_ENV to " 4444 ")
            )
        ).isEqualTo("4444")
    }

    @Test
    fun `non numeric port fails with an actionable message`() {
        assertThatThrownBy {
            MachineExecRequests.port(
                mapOf(MachineExecRequests.PORT_ENV to "abc")
            )
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("MACHINE_EXEC_PORT must be a number, got 'abc'")
    }

    @Test
    fun `out of range port fails with an actionable message`() {
        assertThatThrownBy {
            MachineExecRequests.port(
                mapOf(MachineExecRequests.PORT_ENV to "70000")
            )
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("MACHINE_EXEC_PORT must be a port")
    }

    @Test
    fun `http base url is converted to a ws url`() {
        assertThat(MachineExecRequests.baseUrl("3333"))
            .isEqualTo("http://127.0.0.1:3333")

        assertThat(MachineExecRequests.wsUrl("3333"))
            .isEqualTo("ws://127.0.0.1:3333")
    }

    @Test
    fun `connect url targets the connect endpoint`() {
        assertThat(MachineExecRequests.connectUrl("3333"))
            .isEqualTo("ws://127.0.0.1:3333/connect")
    }

    @Test
    fun `attach url uses the process id as a path segment`() {
        val url = MachineExecRequests.attachUrl(123, "3333")

        assertThat(url)
            .isEqualTo("ws://127.0.0.1:3333/attach/123")

        // Regression guard: machine-exec rejects the query-parameter form.
        assertThat(url)
            .doesNotContain("?")
            .doesNotContain("id=")
    }

    @Test
    fun `command without working directory is left untouched`() {
        assertThat(MachineExecRequests.composeCommand("npm run start", null))
            .isEqualTo("npm run start")

        assertThat(MachineExecRequests.composeCommand("npm run start", "  "))
            .isEqualTo("npm run start")
    }

    @Test
    fun `command is prefixed with a cd into the working directory`() {
        assertThat(
            MachineExecRequests.composeCommand("npm run start", "/projects/sample")
        ).isEqualTo("cd '/projects/sample' && npm run start")
    }

    @Test
    fun `single quotes in the working directory are escaped`() {
        assertThat(
            MachineExecRequests.composeCommand("ls", "/projects/it's here")
        ).isEqualTo("cd '/projects/it'\\''s here' && ls")
    }

    @Test
    fun `create request is a json rpc 2 create process request`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.createRequest(7, "npm run start", "tools")
            )
        )

        assertThat(json["jsonrpc"].asText()).isEqualTo("2.0")
        assertThat(json["method"].asText()).isEqualTo("create")
        assertThat(json["id"].isNumber).isTrue()
        assertThat(json["id"].asInt()).isEqualTo(7)

        val params = json["params"]

        assertThat(params["type"].asText()).isEqualTo("process")
        assertThat(params["container"].asText()).isEqualTo("tools")

        val cmd = params["cmd"]

        assertThat(cmd.isArray).isTrue()
        assertThat(cmd.size()).isEqualTo(3)
        assertThat(cmd[0].asText()).isEqualTo("/bin/sh")
        assertThat(cmd[1].asText()).isEqualTo("-c")
        assertThat(cmd[2].asText()).isEqualTo("npm run start")
    }

    @Test
    fun `create request embeds the composed command`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.createRequest(
                    1,
                    "npm run start",
                    "tools",
                    "/projects/sample"
                )
            )
        )

        assertThat(json["params"]["cmd"][2].asText())
            .isEqualTo("cd '/projects/sample' && npm run start")
    }

    @Test
    fun `create request has no error member`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.createRequest(2, "ls", "tools")
            )
        )

        assertThat(json.has("error")).isFalse()
        assertThat(json["params"].fieldNames().asSequence().toList())
            .containsExactlyInAnyOrder("cmd", "type", "container")
    }

    @Test
    fun `check request is a json rpc 2 check of the execution id`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.checkRequest(11, 42)
            )
        )

        assertThat(json["jsonrpc"].asText()).isEqualTo("2.0")
        assertThat(json["method"].asText()).isEqualTo("check")
        assertThat(json["id"].asInt()).isEqualTo(11)

        val params = json["params"]

        assertThat(params.isObject).isTrue()
        assertThat(params["id"].asInt()).isEqualTo(42)
        assertThat(params.fieldNames().asSequence().toList())
            .containsExactly("id")
    }

    @Test
    fun `check request request id differs from the execution id`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.checkRequest(7, 99)
            )
        )

        // The JSON-RPC id must not be confused with the process id.
        assertThat(json["id"].asInt()).isEqualTo(7)
        assertThat(json["params"]["id"].asInt()).isEqualTo(99)
    }

    @Test
    fun `check request has no error member`() {
        val json = Json.mapper.readTree(
            Json.mapper.writeValueAsString(
                MachineExecRequests.checkRequest(3, 5)
            )
        )

        assertThat(json.has("error")).isFalse()
        assertThat(json.has("result")).isFalse()
    }
}
