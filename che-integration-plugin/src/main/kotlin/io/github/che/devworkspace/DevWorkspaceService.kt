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
 * Provides access to DevWorkspace custom resources through the Kubernetes API.
 *
 * Retrieves DevWorkspace resources, extracts the original Devfile YAML stored
 * in workspace annotations, and provides access to commands defined in the
 * resolved workspace specification.
 *
 * @property apiClient Kubernetes API client used to communicate with the cluster.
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
         * Creates and configures a Jackson [ObjectMapper] for DevWorkspace
         * resource deserialization.
         *
         * Attempts to register the Jackson Kotlin module dynamically so Kotlin
         * types can be handled correctly. If the module is unavailable or
         * registration fails, the mapper is returned without it.
         *
         * @return A configured Jackson [ObjectMapper].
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
     * Retrieves a DevWorkspace resource from the specified namespace.
     *
     * Fetches the resource using its namespace and name, validates the API
     * response, and converts the returned resource into a string-keyed map.
     *
     * @param namespace Kubernetes namespace containing the DevWorkspace.
     * @param name Name of the DevWorkspace resource.
     * @return The DevWorkspace resource represented as a map.
     * @throws IllegalStateException if the API response is unsuccessful
     * or does not contain a resource object.
     * @throws com.fasterxml.jackson.core.JsonProcessingException if the
     * resource cannot be deserialized.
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
     * Retrieves the original Devfile YAML stored in the DevWorkspace annotation.
     *
     * Reads the DevWorkspace resource and extracts the content associated with
     * the [DEVFILE_ANNOTATION] metadata annotation.
     *
     * Returns `null` if the annotation is missing, null, or contains blank content.
     *
     * @param namespace Kubernetes namespace containing the DevWorkspace.
     * @param name Name of the DevWorkspace resource.
     * @return The original Devfile YAML content, or `null` if the annotation
     * is unavailable or blank.
     * @throws IllegalStateException if the DevWorkspace resource cannot be retrieved.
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
     * Retrieves commands from the resolved DevWorkspace specification.
     *
     * Extracts commands from `spec.template.commands` in the DevWorkspace
     * resource. These are resolved workspace commands and may include
     * additional commands injected by the workspace platform.
     *
     * Each command is returned as a map with string keys.
     *
     * @param namespace Kubernetes namespace containing the DevWorkspace.
     * @param name Name of the DevWorkspace resource.
     * @return A list of resolved workspace commands, or an empty list if
     * the commands section is missing or contains no valid command maps.
     * @throws IllegalStateException if the DevWorkspace resource cannot be retrieved.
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
