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

/**
 * Represents an endpoint exposed by a Devfile container component.
 *
 * Contains the endpoint name, target port, communication protocol,
 * exposure configuration, and optional URL and path attributes.
 *
 * @property name Name of the endpoint.
 * @property targetPort Port on which the endpoint is exposed.
 * @property protocol Communication protocol used by the endpoint, such as HTTP or HTTPS.
 * @property url Optional public URL provided through the DevWorkspace endpoint attributes.
 * @property exposure Exposure configuration of the endpoint, such as public or internal.
 * @property path Optional endpoint path provided through the DevWorkspace endpoint attributes.
 */
data class DevfileEndpoint(
    val name: String,
    val targetPort: Int,
    val protocol: String,
    val url: String?,
    val exposure: String,
    val path: String? = null
)

/**
 * Extracts endpoint definitions from a DevWorkspace resource represented as JSON.
 *
 * Reads container components and their endpoint definitions from the
 * DevWorkspace specification, validates endpoint names and target ports,
 * and extracts optional endpoint URL and path attributes.
 *
 * @property objectMapper Jackson [ObjectMapper] used to parse DevWorkspace JSON.
 */
class DevWorkspaceEndpointService(
    private val objectMapper: ObjectMapper = ObjectMapper()
) {

    /**
     * Extracts valid endpoints from the supplied DevWorkspace JSON.
     *
     * Traverses the components under `spec.template.components` and processes
     * endpoints declared by container components. Components without a container
     * definition and containers without an endpoint array are skipped.
     *
     * An endpoint is skipped if its name is blank or its target port is outside
     * the valid TCP/UDP port range of 1 to 65535.
     *
     * Optional URL and path values are extracted from the endpoint attributes:
     * - `controller.devfile.io/endpoint-url`
     * - `controller.devfile.io/endpoint-path`
     *
     * @param devWorkspaceJson JSON representation of the DevWorkspace resource.
     * @return A list of valid [DevfileEndpoint] instances, or an empty list
     * if no valid container endpoints are found.
     * @throws com.fasterxml.jackson.core.JsonProcessingException if the JSON
     * content cannot be parsed.
     */
    fun getEndpoints(devWorkspaceJson: String): List<DevfileEndpoint> {
        val root = objectMapper.readTree(devWorkspaceJson)

        val components = root
            .path("spec")
            .path("template")
            .path("components")

        if (!components.isArray) {
            return emptyList()
        }

        return components.flatMap { component ->
            val container = component.path("container")

            if (!container.isObject) {
                return@flatMap emptyList()
            }

            val endpoints = container.path("endpoints")

            if (!endpoints.isArray) {
                return@flatMap emptyList()
            }

            endpoints.mapNotNull { endpoint ->
                val name = endpoint.path("name").asText("")
                val targetPort = endpoint.path("targetPort").asInt(0)

                if (name.isBlank() || targetPort !in 1..65535) {
                    return@mapNotNull null
                }

                val attributes = endpoint.path("attributes")

                /**
                 * Retrieves a non-blank string value from the endpoint attributes.
                 *
                 * @param key Attribute key to look up.
                 * @return The attribute value, or `null` if the attribute is
                 * missing, null, or blank.
                 */
                fun attribute(key: String): String? =
                    attributes.path(key)
                        .takeUnless { it.isMissingNode || it.isNull }
                        ?.asText()
                        ?.takeIf { it.isNotBlank() }

                DevfileEndpoint(
                    name = name,
                    targetPort = targetPort,
                    protocol = endpoint.path("protocol").asText("http"),
                    url = attribute("controller.devfile.io/endpoint-url"),
                    exposure = endpoint.path("exposure").asText(""),
                    path = attribute("controller.devfile.io/endpoint-path")
                )
            }
        }
    }
}
