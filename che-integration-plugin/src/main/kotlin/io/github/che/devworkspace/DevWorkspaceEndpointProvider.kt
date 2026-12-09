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
 * Resolves DevWorkspace endpoints and their corresponding public URLs.
 *
 * Retrieves endpoint information from the DevWorkspace custom resource and,
 * when an endpoint does not provide a URL directly, resolves its public URL
 * using the associated OpenShift Route.
 *
 * @property apiClient Kubernetes API client used to access DevWorkspace
 * and OpenShift custom resources.
 * @property namespace Namespace containing the DevWorkspace.
 * @property devWorkspaceName Name of the DevWorkspace whose endpoints are resolved.
 * @property endpointService Service responsible for extracting endpoint
 * information from DevWorkspace resource content.
 *
 * @throws IllegalStateException if the DevWorkspace namespace or name is missing.
 */
class DevWorkspaceEndpointProvider(
    private val apiClient: ApiClient,
    namespace: String?,
    devWorkspaceName: String?,
    private val endpointService: DevWorkspaceEndpointService =
        DevWorkspaceEndpointService()
) {

    /**
     * Validated namespace of the current DevWorkspace.
     *
     * @throws IllegalStateException if the namespace is null or blank.
     */
    private val workspaceNamespace = namespace
        ?.takeIf { it.isNotBlank() }
        ?: error("DevWorkspace namespace is not available")

    /**
     * Validated name of the current DevWorkspace.
     *
     * @throws IllegalStateException if the DevWorkspace name is null or blank.
     */
    private val workspaceName = devWorkspaceName
        ?.takeIf { it.isNotBlank() }
        ?: error("DevWorkspace name is not available")

    /** Jackson mapper used to convert Kubernetes resource objects to JSON. */
    private val objectMapper = ObjectMapper()

    /** Lazily initialized Kubernetes API for accessing custom resources. */
    private val customObjectsApi by lazy {
        CustomObjectsApi(apiClient)
    }

    /**
     * Retrieves the endpoints declared in the current DevWorkspace.
     *
     * Fetches the DevWorkspace custom resource from the Kubernetes API,
     * converts it to JSON, and delegates endpoint extraction to [endpointService].
     *
     * @return The list of [DevfileEndpoint] instances declared in the DevWorkspace.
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
     * Resolves the public URL for a DevWorkspace endpoint.
     *
     * First checks whether the matching DevWorkspace endpoint already provides
     * a URL. If no URL is available, retrieves the DevWorkspace ID and searches
     * the namespace's OpenShift Routes for a route matching the expected
     * workspace service, component, target port, and endpoint name.
     *
     * The returned URL uses HTTPS when the specified protocol is `https`;
     * otherwise, it uses HTTP.
     *
     * @param component Name of the Devfile component exposing the endpoint.
     * @param targetPort Port exposed by the endpoint and targeted by the route.
     * @param endpointName Name of the DevWorkspace endpoint.
     * @param protocol Endpoint protocol used to determine the URL scheme.
     * @return The resolved public endpoint URL, or `null` if the workspace ID
     * or a matching OpenShift Route cannot be found.
     * @throws ApiException if a Kubernetes API request fails.
     */
    fun getEndpointUrl(
        component: String,
        targetPort: Int,
        endpointName: String,
        protocol: String
    ): String? {

        // First check whether the DevWorkspace endpoint already provides a URL.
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
