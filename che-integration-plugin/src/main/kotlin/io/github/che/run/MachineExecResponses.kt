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

/**
 * Pure interpretation of machine-exec JSON-RPC responses.
 *
 * Kept free of OkHttp and sockets so the most correctness-critical protocol
 * logic - request id matching, error/result discrimination and result type
 * guards - is unit testable.
 *
 * Every accessor is defensive: a response that cannot be matched to the
 * expected request id, carries a JSON-RPC error, or has a missing/invalid
 * `result` yields `null` instead of a made-up value.
 */
internal object MachineExecResponses {

    /**
     * Whether [json] answers the JSON-RPC request [requestId].
     *
     * The server echoes the request id; notifications (no id) and responses to
     * other, still pending requests never match.
     */
    fun matchesId(json: JsonNode, requestId: Int): Boolean =
        intValue(json["id"]) == requestId

    /**
     * Renders the JSON-RPC `error` member of [json], if present.
     */
    fun errorMessage(json: JsonNode): String? =
        json["error"]?.takeIf { !it.isNull }?.toString()

    /**
     * Extracts the process id from a "create" response, or `null` when the
     * response is an error, answers another request or carries no valid id.
     */
    fun createdProcessId(json: JsonNode, requestId: Int): Int? =
        resultValue(json, requestId)?.takeIf { it >= 0 }

    /**
     * Extracts the exit status from a "check" response, or `null` when the
     * status cannot be determined.
     *
     * machine-exec's `check` semantics are not fully documented, so anything
     * that is not a plausible, non-negative exit code is reported as unknown.
     */
    fun checkedStatus(json: JsonNode, requestId: Int): Int? =
        resultValue(json, requestId)?.takeIf { it >= 0 }

    private fun resultValue(json: JsonNode, requestId: Int): Int? {
        if (!matchesId(json, requestId)) {
            return null
        }

        if (errorMessage(json) != null) {
            return null
        }

        return intValue(json["result"])
    }

    /**
     * Reads [node] as an int, accepting both numeric and numeric-text values
     * and rejecting booleans, objects, arrays and anything unparseable.
     */
    private fun intValue(node: JsonNode?): Int? {
        if (node == null || node.isNull || node.isMissingNode) {
            return null
        }

        return when {
            node.isNumber -> node.asInt(Int.MIN_VALUE)
                .takeIf { it != Int.MIN_VALUE }

            node.isTextual -> node.asText().trim().toIntOrNull()

            else -> null
        }
    }
}
