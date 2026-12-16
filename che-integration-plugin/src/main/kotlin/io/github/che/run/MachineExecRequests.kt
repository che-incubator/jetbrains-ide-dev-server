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
import com.fasterxml.jackson.databind.node.ObjectNode
import io.github.che.Json

/**
 * Pure construction of the machine-exec URLs and JSON-RPC requests.
 *
 * Kept free of OkHttp, sockets and hidden environment access so the wire
 * format - notably the `/attach/<id>` path style - can be unit tested.
 */
internal object MachineExecRequests {

    const val PORT_ENV = "MACHINE_EXEC_PORT"

    const val DEFAULT_PORT = "3333"

    private const val MIN_PORT = 1

    private const val MAX_PORT = 65_535

    /**
     * Resolves the machine-exec port, falling back to [DEFAULT_PORT].
     *
     * A blank value falls back to the default; a non-numeric or out-of-range
     * value fails fast with an actionable message instead of surfacing as an
     * opaque OkHttp URL error.
     *
     * @throws IllegalArgumentException when [PORT_ENV] is not a valid port.
     */
    fun port(env: Map<String, String> = System.getenv()): String {
        val raw = env[PORT_ENV]?.takeIf { it.isNotBlank() }
            ?: return DEFAULT_PORT

        val port = raw.trim().toIntOrNull()
            ?: throw IllegalArgumentException(
                "$PORT_ENV must be a number, got '$raw'"
            )

        require(port in MIN_PORT..MAX_PORT) {
            "$PORT_ENV must be a port between $MIN_PORT and $MAX_PORT, " +
                "got '$raw'"
        }

        return port.toString()
    }

    fun baseUrl(port: String = port()): String = "http://127.0.0.1:$port"

    /**
     * Converts the base HTTP URL to a WebSocket URL.
     */
    fun wsUrl(port: String = port()): String =
        baseUrl(port).replaceFirst("http://", "ws://")

    fun connectUrl(port: String = port()): String = "${wsUrl(port)}/connect"

    /**
     * machine-exec expects the process id as a path segment, not as a query
     * parameter: `ws://host:port/attach/<id>`.
     */
    fun attachUrl(processId: Int, port: String = port()): String =
        "${wsUrl(port)}/attach/$processId"

    /**
     * Prepends a `cd '<dir>' &&` preamble when a working directory is given.
     * Single quotes inside the directory are escaped shell-style.
     */
    fun composeCommand(commandLine: String, workingDir: String?): String =
        if (workingDir.isNullOrBlank()) {
            commandLine
        } else {
            "cd '${workingDir.replace("'", "'\\''")}' && $commandLine"
        }

    /**
     * Builds the JSON-RPC 2.0 "create" request for a machine-exec process.
     */
    fun createRequest(
        id: Int,
        commandLine: String,
        component: String,
        workingDir: String? = null
    ): ObjectNode {
        val mapper = Json.mapper

        val params = mapper.createObjectNode().apply {
            putArray("cmd")
                .add("/bin/sh")
                .add("-c")
                .add(composeCommand(commandLine, workingDir))

            put("type", "process")
            put("container", component)
        }

        return mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("method", "create")
            put("id", id)
            set<JsonNode>("params", params)
        }
    }

    /**
     * Builds the JSON-RPC 2.0 "check" request for a machine-exec process.
     *
     * `check` is sent over the (still open) `/connect` socket and returns the
     * process exit status, which the `/attach/<id>` stream never carries.
     *
     * @param id the JSON-RPC request id, distinct from [executionId].
     * @param executionId the process id returned by "create".
     */
    fun checkRequest(id: Int, executionId: Int): ObjectNode {
        val mapper = Json.mapper

        val params = mapper.createObjectNode().apply {
            put("id", executionId)
        }

        return mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("method", "check")
            put("id", id)
            set<JsonNode>("params", params)
        }
    }
}
