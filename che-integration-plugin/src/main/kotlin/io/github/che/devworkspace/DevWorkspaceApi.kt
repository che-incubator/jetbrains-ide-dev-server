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
import io.kubernetes.client.custom.V1Patch
import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.util.generic.KubernetesApiResponse
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesApi
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesObject
import io.kubernetes.client.util.generic.options.PatchOptions

/**
 * Access to the DevWorkspace custom resource.
 *
 * Owns the resource coordinates and the response handling shared by every reader and writer
 * of DevWorkspaces, so the API group, the version and the error text are defined once.
 *
 * - CRD group: workspace.devfile.io
 * - version: v1alpha2
 * - resource: devworkspaces
 *
 * @param api the kubernetes api to operate on
 * @param mapper the mapper used to read the DevWorkspace
 */
internal class DevWorkspaceApi private constructor(
    private val api: DynamicKubernetesApi,
    private val mapper: ObjectMapper = Json.mapper
) {

    companion object {
        private const val API_GROUP = "workspace.devfile.io"
        private const val API_VERSION = "v1alpha2"
        private const val RESOURCE_PLURAL = "devworkspaces"

        /**
         * Creates an API operating on the DevWorkspaces reached through [apiClient].
         *
         * @param apiClient kubernetes client to use in the dynamic kubernetes api
         * @param mapper the mapper used to read the DevWorkspace and write the patch
         */
        fun create(
            apiClient: ApiClient,
            mapper: ObjectMapper = Json.mapper
        ): DevWorkspaceApi = DevWorkspaceApi(
            DynamicKubernetesApi(API_GROUP, API_VERSION, RESOURCE_PLURAL, apiClient),
            mapper
        )

        /**
         * Creates an API operating on the given [api]. Injects the kubernetes api; used by tests.
         *
         * @param api the kubernetes api to operate on
         * @param mapper the mapper used to read the DevWorkspace and write the patch
         */
        internal fun create(
            api: DynamicKubernetesApi,
            mapper: ObjectMapper = Json.mapper
        ): DevWorkspaceApi = DevWorkspaceApi(api, mapper)
    }

    /**
     * Reads the DevWorkspace as an untyped map.
     *
     * @param namespace The namespace of the DevWorkspace.
     * @param name The name of the DevWorkspace.
     * @throws ApiException if the Kubernetes API call fails.
     */
    @Throws(ApiException::class)
    fun read(namespace: String, name: String): Map<String, Any?> {
        val response = api.get(namespace, name)
        requireSuccess(response, "read", namespace, name)
        val workspace = response.`object`
            ?: throw IllegalStateException("Empty response while reading $namespace/$name")
        return mapper.readDevWorkspace(workspace)
    }

    /**
     * Turns an unsuccessful API response into an [ApiException] carrying the status code and a
     * message the user can act on.
     *
     * @param response the response of the API call
     * @param action the operation that failed, used in the message ("read", "patch", ...)
     * @param namespace The namespace of the DevWorkspace.
     * @param name The name of the DevWorkspace.
     * @throws ApiException if the response is not successful.
     */
    @Throws(ApiException::class)
    private fun requireSuccess(
        response: KubernetesApiResponse<DynamicKubernetesObject>,
        action: String,
        namespace: String,
        name: String
    ) {
        if (response.isSuccess) {
            return
        }
        val status = response.status
        throw ApiException(
            "Could not $action $namespace/$name: ${describe(action, status?.message, status?.code)}",
            status?.code ?: 0,
            null,
            null
        )
    }

    /**
     * Patches the DevWorkspace custom resource.
     *
     * @param namespace The namespace of the DevWorkspace.
     * @param name The name of the DevWorkspace.
     * @param patchBody The patch body, which can be a String or any object that can be serialized to JSON.
     * @param patchFormat The patch format (JSON Patch, Strategic Merge Patch, etc.)
     * @throws ApiException if the Kubernetes API call fails.
     */
    @Throws(ApiException::class)
    fun patch(namespace: String, name: String, patchBody: Any, patchFormat: String) {
        val v1Patch = V1Patch(serialize(patchBody))

        thisLogger().info("Patching DevWorkspace $namespace/$name using $patchFormat")
        val response = api.patch(
            namespace,
            name,
            patchFormat,
            v1Patch,
            PatchOptions()
        )
        requireSuccess(response, "patch", namespace, name)
        thisLogger().info("Successfully patched DevWorkspace $namespace/$name")
    }

    /**
     * Turns an API status into a message the user can act on.
     */
    private fun describe(action: String, message: String?, code: Int?): String {
        val reason = message ?: "Unknown error"
        return when (code) {
            403 ->
                "You are not allowed to ${permissionVerb(action)} this workspace (403): $reason"
            404 ->
                "The workspace no longer exists (404): $reason"
            409, 422 ->
                "The workspace changed, please try again ($code): $reason"
            else ->
                "$reason (code: ${code ?: 0})"
        }
    }

    private fun permissionVerb(action: String): String =
        if (action == "read") "read" else "update"

    private fun serialize(body: Any): String =
        when (body) {
            is String -> body
            else -> mapper.writeValueAsString(body)
        }
}
