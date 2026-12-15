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

import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.thisLogger
import io.github.che.Json
import io.kubernetes.client.openapi.ApiClient

internal class DevWorkspaceService(
    apiClient: ApiClient,
    mapper: ObjectMapper = Json.mapper) {

    companion object {
        private const val DEVFILE_ANNOTATION = "che.eclipse.org/devfile"
    }

    private val api = DevWorkspaceApi.create(apiClient, mapper)

    fun getWorkspace(
        namespace: String,
        name: String
    ): Map<String, Any?> = api.read(namespace, name)

    /**
     * Returns the original Devfile YAML stored in the DevWorkspace annotation.
     */
    fun getDevfileContent(
        namespace: String,
        name: String
    ): String? {
        val workspace = getWorkspace(namespace, name)

        val metadata = workspace["metadata"] as? Map<*, *>
        val annotations = metadata?.get("annotations") as? Map<*, *>

        val content = annotations?.get(DEVFILE_ANNOTATION) as? String

        if (content.isNullOrBlank()) {
            thisLogger().warn(
                "Original Devfile annotation '$DEVFILE_ANNOTATION' " +
                        "not found for workspace $namespace/$name"
            )
            return null
        }

        return content
    }

}
