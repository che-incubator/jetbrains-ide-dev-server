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

import com.fasterxml.jackson.databind.JsonNode
import io.github.che.Json
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MachineExecResponsesTest {

    private fun json(text: String): JsonNode = Json.mapper.readTree(text)

    @Test
    fun `create response yields the process id`() {
        val response = json("""{"jsonrpc":"2.0","result":42,"id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7))
            .isEqualTo(42)
    }

    @Test
    fun `create response with a numeric text result yields the process id`() {
        val response = json("""{"jsonrpc":"2.0","result":"42","id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7))
            .isEqualTo(42)
    }

    @Test
    fun `create response with an error yields no process id`() {
        val response = json(
            """
            {"jsonrpc":"2.0","error":{"code":-32602,"message":"bad params"},"id":7}
            """.trimIndent()
        )

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
        assertThat(MachineExecResponses.errorMessage(response))
            .contains("bad params")
    }

    @Test
    fun `create response for another request id is ignored`() {
        val response = json("""{"jsonrpc":"2.0","result":42,"id":8}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `create response without a result yields no process id`() {
        val response = json("""{"jsonrpc":"2.0","id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `create response with a null result yields no process id`() {
        val response = json("""{"jsonrpc":"2.0","result":null,"id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `create response with an invalid result yields no process id`() {
        val response = json("""{"jsonrpc":"2.0","result":"abc","id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `create response with a negative result yields no process id`() {
        val response = json("""{"jsonrpc":"2.0","result":-3,"id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `create response with an object result yields no process id`() {
        val response = json("""{"jsonrpc":"2.0","result":{"id":42},"id":7}""")

        assertThat(MachineExecResponses.createdProcessId(response, 7)).isNull()
    }

    @Test
    fun `check response yields the exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":1,"id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isEqualTo(1)
    }

    @Test
    fun `check response yields a zero exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":0,"id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isEqualTo(0)
    }

    @Test
    fun `check response with a numeric text result yields the exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":"127","id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9))
            .isEqualTo(127)
    }

    @Test
    fun `check response with an error yields no exit status`() {
        val response = json(
            """
            {"jsonrpc":"2.0","error":{"code":-32601,"message":"method not found"},"id":9}
            """.trimIndent()
        )

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response for another request id is ignored`() {
        val response = json("""{"jsonrpc":"2.0","result":1,"id":10}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response without a result yields no exit status`() {
        val response = json("""{"jsonrpc":"2.0","id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response with a null result yields no exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":null,"id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response with an invalid result yields no exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":"unknown","id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response with a negative result yields no exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":-1,"id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `check response with a boolean result yields no exit status`() {
        val response = json("""{"jsonrpc":"2.0","result":true,"id":9}""")

        assertThat(MachineExecResponses.checkedStatus(response, 9)).isNull()
    }

    @Test
    fun `response without an id matches no request`() {
        val response = json("""{"jsonrpc":"2.0","result":5}""")

        assertThat(MachineExecResponses.matchesId(response, 1)).isFalse()
        assertThat(MachineExecResponses.checkedStatus(response, 1)).isNull()
    }

    @Test
    fun `response with a matching id is recognised`() {
        val response = json("""{"jsonrpc":"2.0","result":5,"id":3}""")

        assertThat(MachineExecResponses.matchesId(response, 3)).isTrue()
        assertThat(MachineExecResponses.matchesId(response, 4)).isFalse()
    }

    @Test
    fun `response without an error member has no error message`() {
        val response = json("""{"jsonrpc":"2.0","result":5,"id":3}""")

        assertThat(MachineExecResponses.errorMessage(response)).isNull()
    }
}
