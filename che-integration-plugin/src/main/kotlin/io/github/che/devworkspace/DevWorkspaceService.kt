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

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.Module
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.thisLogger
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesApi

/**
 * Provides access to DevWorkspace custom resources.
 *
 * @property apiClient Kubernetes API client.
 */
internal class DevWorkspaceService(
    apiClient: ApiClient
) {

    companion object {
        private const val API_GROUP = "workspace.devfile.io"
        private const val API_VERSION = "v1alpha2"
        private const val RESOURCE_PLURAL = "devworkspaces"
        private const val DEVFILE_ANNOTATION = "che.eclipse.org/devfile"
        private val WORKSPACE_TYPE =
            object : TypeReference<Map<String, Any?>>() {}

        /**
         * Creates a Jackson mapper with optional Kotlin module support.
         *
         * @return Configured ObjectMapper.
         */
        private fun createObjectMapper(): ObjectMapper {
            val mapper = ObjectMapper()
            try {
                val moduleClass = Class.forName(
                    "com.fasterxml.jackson.module.kotlin.KotlinModule"
                )
                mapper.registerModule(
                    moduleClass.getDeclaredConstructor().newInstance() as Module
                )
            } catch (e: Exception) {
                thisLogger().warn(
                    "Could not register Kotlin Jackson module", e
                )
            }
            return mapper
        }
    }

    private val mapper = createObjectMapper()

    private val api = DynamicKubernetesApi(
        API_GROUP,
        API_VERSION,
        RESOURCE_PLURAL,
        apiClient
    )

    /**
     * Retrieves a DevWorkspace resource.
     *
     * @param namespace Kubernetes namespace.
     * @param name DevWorkspace name.
     * @return DevWorkspace resource as a map.
     * @throws IllegalStateException if the API response is unsuccessful or empty.
     */
    fun getWorkspace(
        namespace: String,
        name: String
    ): Map<String, Any?> {
        val response = api.get(namespace, name)

        check(response.isSuccess) {
            "Could not read DevWorkspace $namespace/$name: ${response.status?.message}"
        }

        val workspace = requireNotNull(response.`object`) {
            "Empty DevWorkspace response for $namespace/$name"
        }

        return mapper.readValue(
            workspace.raw.toString(),
            WORKSPACE_TYPE
        )
    }

    /**
     * Retrieves the original Devfile YAML from the workspace annotation.
     *
     * @param namespace Kubernetes namespace.
     * @param name DevWorkspace name.
     * @return Devfile YAML, or null if unavailable or blank.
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

    /**
     * Retrieves resolved commands from the DevWorkspace specification.
     *
     * @param namespace Kubernetes namespace.
     * @param name DevWorkspace name.
     * @return List of resolved workspace commands.
     */
    fun getCommands(
        namespace: String,
        name: String
    ): List<Map<String, Any?>> {
        val workspace = getWorkspace(namespace, name)

        val spec = workspace["spec"] as? Map<*, *>
        val template = spec?.get("template") as? Map<*, *>
        val commands = template?.get("commands") as? List<*>

        return commands.orEmpty()
            .filterIsInstance<Map<*, *>>()
            .map { command ->
                command.entries.associate { (key, value) ->
                    key.toString() to value
                }
            }
    }
}
