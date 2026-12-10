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

import io.github.che.devworkspace.DevWorkspaceEndpointService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.thisLogger
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.apis.CustomObjectsApi

/**
 * Resolves DevWorkspace endpoints using Kubernetes and OpenShift Routes.
 *
 * @property apiClient Kubernetes API client.
 * @property namespace DevWorkspace namespace.
 * @property devWorkspaceName DevWorkspace name.
 * @property endpointService Service for extracting endpoint information.
 */
class DevWorkspaceEndpointProvider(
    private val apiClient: ApiClient,
    namespace: String?,
    devWorkspaceName: String?,
    private val endpointService: DevWorkspaceEndpointService =
        DevWorkspaceEndpointService()
) {

    private val workspaceNamespace = namespace
        ?.takeIf { it.isNotBlank() }
        ?: error("DevWorkspace namespace is not available")

    private val workspaceName = devWorkspaceName
        ?.takeIf { it.isNotBlank() }
        ?: error("DevWorkspace name is not available")

    private val objectMapper = ObjectMapper()

    private val customObjectsApi by lazy {
        CustomObjectsApi(apiClient)
    }

    /**
     * Retrieves endpoints declared in the DevWorkspace.
     *
     * @return List of DevWorkspace endpoints.
     * @throws ApiException if the Kubernetes API request fails.
     */
    fun getEndpoints(): List<DevfileEndpoint> {
        val resource = customObjectsApi
            .getNamespacedCustomObject(
                "workspace.devfile.io",
                "v1alpha2",
                workspaceNamespace,
                "devworkspaces",
                workspaceName
            )
            .execute()

        val workspaceJson = objectMapper.writeValueAsString(resource)

        return endpointService.getEndpoints(workspaceJson)
    }

    /**
     * Resolves an endpoint URL using its DevWorkspace endpoint or OpenShift Route.
     *
     * @param component Devfile component name.
     * @param targetPort Endpoint target port.
     * @param endpointName Endpoint name.
     * @param protocol Endpoint protocol.
     * @return Resolved public URL, or null if no matching route is found.
     * @throws ApiException if a Kubernetes API request fails.
     */
    fun getEndpointUrl(
        component: String,
        targetPort: Int,
        endpointName: String,
        protocol: String
    ): String? {

        // Use the endpoint URL when available.
        val endpoint = getEndpoints().firstOrNull {
            it.targetPort == targetPort &&
                    it.name == endpointName
        }

        endpoint?.url?.takeIf { it.isNotBlank() }?.let {
            return it
        }

        // Retrieve the DevWorkspace resource.
        val workspace = customObjectsApi
            .getNamespacedCustomObject(
                "workspace.devfile.io",
                "v1alpha2",
                workspaceNamespace,
                "devworkspaces",
                workspaceName
            )
            .execute()

        val workspaceJson: JsonNode = objectMapper.valueToTree(workspace)

        val workspaceId = workspaceJson
            .path("status")
            .path("devworkspaceId")
            .asText("")
            .takeIf { it.isNotBlank() }
            ?: return null

        // Retrieve OpenShift Routes.
        val routes = customObjectsApi
            .listNamespacedCustomObject(
                "route.openshift.io",
                "v1",
                workspaceNamespace,
                "routes"
            )
            .execute()

        val routesJson: JsonNode = objectMapper.valueToTree(routes)

        val workspacePrefix = if (workspaceId.startsWith("workspace")) {
            workspaceId
        } else {
            "workspace$workspaceId"
        }

        val expectedService = "$workspacePrefix-service"
        val expectedRouteSuffix = "-$component-$targetPort-$endpointName"

        thisLogger().info(
            "Resolving endpoint: workspace=$workspacePrefix, " +
                    "component=$component, port=$targetPort, endpoint=$endpointName"
        )

        val matchingRoute = routesJson.path("items")
            .elements()
            .asSequence()
            .firstOrNull { route: JsonNode ->

                val spec = route.path("spec")

                val routeName = route.path("metadata").path("name").asText()
                val serviceName = spec.path("to").path("name").asText()
                val routePort = spec.path("port").path("targetPort").asInt(-1)
                val host = spec.path("host").asText()

                val matches = routeName.startsWith("$workspacePrefix-") &&
                        routeName.endsWith(expectedRouteSuffix) &&
                        serviceName == expectedService &&
                        routePort == targetPort &&
                        host.isNotBlank()

                thisLogger().info(
                    "Route check: name=$routeName, service=$serviceName, port=$routePort, expectedPort=$targetPort, matches=$matches"
                )

                matches
            }

        if (matchingRoute == null) {
            thisLogger().warn(
                "No matching Route found for workspace=$workspacePrefix, " +
                        "component=$component, port=$targetPort, endpoint=$endpointName"
            )
            return null
        }

        val host = matchingRoute.path("spec").path("host").asText()

        val scheme = if (protocol.equals("https", ignoreCase = true)) {
            "https"
        } else {
            "http"
        }

        val url = "$scheme://$host"

        thisLogger().info("Resolved public endpoint URL: $url")

        return url
    }
}
