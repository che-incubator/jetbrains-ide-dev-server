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

data class DevfileEndpoint(
    val name: String,
    val targetPort: Int,
    val protocol: String,
    val url: String?,
    val exposure: String,
    val path: String? = null
)

class DevWorkspaceEndpointService(
    private val objectMapper: ObjectMapper = ObjectMapper()
) {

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
