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
import com.google.gson.JsonParser
import io.kubernetes.client.custom.V1Patch
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.models.V1Status
import io.kubernetes.client.util.generic.KubernetesApiResponse
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesApi
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesObject
import io.kubernetes.client.util.generic.options.PatchOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Tests the response handling of [DevWorkspaceApi]: the successful reads, the patch body
 * serialization and the error mapping the user sees for failed reads and patches.
 */
class DevWorkspaceApiTest {

    private lateinit var mockApi: DynamicKubernetesApi
    private lateinit var mapper: ObjectMapper
    private lateinit var devWorkspaceApi: DevWorkspaceApi

    private val namespace = "test-namespace"
    private val workspaceName = "test-workspace"
    private val patchFormat = V1Patch.PATCH_FORMAT_JSON_PATCH

    @BeforeEach
    fun setUp() {
        mockApi = mockk(relaxed = true)
        mapper = ObjectMapper()
        devWorkspaceApi = DevWorkspaceApi.create(mockApi, mapper)
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `read returns the workspace parsed from the response object`() {
        every { mockApi.get(namespace, workspaceName) } returns
            successResponse(workspaceJson(started = true))

        val workspace = devWorkspaceApi.read(namespace, workspaceName)

        assertThat(workspace["apiVersion"]).isEqualTo("workspace.devfile.io/v1alpha2")
        assertThat(workspace["kind"]).isEqualTo("DevWorkspace")
        @Suppress("UNCHECKED_CAST")
        val metadata = workspace["metadata"] as Map<String, Any?>
        assertThat(metadata["name"]).isEqualTo(workspaceName)
        assertThat(metadata["namespace"]).isEqualTo(namespace)
        @Suppress("UNCHECKED_CAST")
        val spec = workspace["spec"] as Map<String, Any?>
        assertThat(spec["started"]).isEqualTo(true)
    }

    @Test
    fun `read throws IllegalStateException when a successful response carries no object`() {
        // a 2xx response without a status object has a null body, the only way to reach this branch
        every { mockApi.get(namespace, workspaceName) } returns
            KubernetesApiResponse<DynamicKubernetesObject>(null, 200)

        val exception = assertThrows(IllegalStateException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception).hasMessageContaining("Empty response while reading $namespace/$workspaceName")
    }

    @Test
    fun `read maps 403 to a not-allowed-to-read message`() {
        every { mockApi.get(namespace, workspaceName) } returns
            failureResponse(httpStatus = 403, message = "Forbidden")

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception.message)
            .contains("Could not read $namespace/$workspaceName:")
            .contains("You are not allowed to read this workspace (403)")
        assertThat(exception.code).isEqualTo(403)
    }

    @Test
    fun `patch maps 403 to a not-allowed-to-update message`() {
        every {
            mockApi.patch(any(), any(), any(), any<V1Patch>(), any<PatchOptions>())
        } returns failureResponse(httpStatus = 403, message = "Forbidden")

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.patch(namespace, workspaceName, """{"spec":{"started":true}}""", patchFormat)
        }
        assertThat(exception.message)
            .contains("Could not patch $namespace/$workspaceName:")
            .contains("You are not allowed to update this workspace (403)")
            .doesNotContain("allowed to read")
        assertThat(exception.code).isEqualTo(403)
    }

    @Test
    fun `read maps 404 to a workspace-no-longer-exists message`() {
        every { mockApi.get(namespace, workspaceName) } returns
            failureResponse(httpStatus = 404, message = "Not Found")

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception.message)
            .contains("The workspace no longer exists (404)")
        assertThat(exception.code).isEqualTo(404)
    }

    @Test
    fun `read maps 409 and 422 to a please-try-again message`() {
        listOf(409, 422).forEach { code ->
            every { mockApi.get(namespace, workspaceName) } returns
                failureResponse(httpStatus = code, message = "Conflict")

            val exception = assertThrows(ApiException::class.java) {
                devWorkspaceApi.read(namespace, workspaceName)
            }
            assertThat(exception.message)
                .contains("The workspace changed, please try again ($code)")
            assertThat(exception.code).isEqualTo(code)
        }
    }

    @Test
    fun `failure with a null status message reports an unknown error`() {
        every { mockApi.get(namespace, workspaceName) } returns
            failureResponse(httpStatus = 500, message = null)

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception.message).contains("Unknown error")
        assertThat(exception.code).isEqualTo(500)
    }

    @Test
    fun `failure with a null status code yields ApiException code 0`() {
        every { mockApi.get(namespace, workspaceName) } returns
            failureResponse(httpStatus = 500, statusCode = null, message = "Server exploded")

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception.message).contains("Server exploded (code: 0)")
        assertThat(exception.code).isEqualTo(0)
    }

    @Test
    fun `failure without any status reports an unknown error and code 0`() {
        every { mockApi.get(namespace, workspaceName) } returns
            KubernetesApiResponse<DynamicKubernetesObject>(null, 500)

        val exception = assertThrows(ApiException::class.java) {
            devWorkspaceApi.read(namespace, workspaceName)
        }
        assertThat(exception.message).contains("Unknown error (code: 0)")
        assertThat(exception.code).isEqualTo(0)
    }

    @Test
    fun `patch passes a String body through to the api unchanged`() {
        mockSuccessfulPatch()
        val patch = slot<V1Patch>()
        val rawBody = """
            [{"op":"test","path":"/metadata/resourceVersion","value":"42"}]
        """.trimIndent()

        devWorkspaceApi.patch(namespace, workspaceName, rawBody, patchFormat)

        verify(exactly = 1) {
            mockApi.patch(namespace, workspaceName, patchFormat, capture(patch), any<PatchOptions>())
        }
        assertThat(patch.captured.value).isEqualTo(rawBody)
    }

    @Test
    fun `patch serializes an object body with the mapper`() {
        mockSuccessfulPatch()
        val patch = slot<V1Patch>()
        val body = mapOf(
            "spec" to mapOf("started" to true),
            "metadata" to mapOf("annotations" to mapOf("che.eclipse.org/restart-in-progress" to "true"))
        )

        devWorkspaceApi.patch(namespace, workspaceName, body, patchFormat)

        verify(exactly = 1) {
            mockApi.patch(namespace, workspaceName, patchFormat, capture(patch), any<PatchOptions>())
        }
        val patched = mapper.readTree(patch.captured.value)
        assertThat(patched.get("spec").get("started").asBoolean()).isTrue()
        assertThat(
            patched.get("metadata")
                .get("annotations")
                .get("che.eclipse.org/restart-in-progress")
                .asText()
        ).isEqualTo("true")
    }

    private fun mockSuccessfulPatch() {
        every {
            mockApi.patch(any(), any(), any(), any<V1Patch>(), any<PatchOptions>())
        } returns successResponse()
    }

    private fun successResponse(
        workspaceJson: String = "{}"
    ): KubernetesApiResponse<DynamicKubernetesObject> {
        val raw = JsonParser.parseString(workspaceJson).asJsonObject
        return KubernetesApiResponse(DynamicKubernetesObject(raw))
    }

    private fun failureResponse(
        httpStatus: Int,
        statusCode: Int? = httpStatus,
        message: String? = "Forbidden"
    ): KubernetesApiResponse<DynamicKubernetesObject> {
        val status = V1Status().apply {
            this.code = statusCode
            this.message = message
        }
        return KubernetesApiResponse(status, httpStatus)
    }

    private fun workspaceJson(started: Boolean): String = """
        {
          "apiVersion": "workspace.devfile.io/v1alpha2",
          "kind": "DevWorkspace",
          "metadata": {
            "name": "$workspaceName",
            "namespace": "$namespace"
          },
          "spec": {
            "started": $started
          }
        }
    """.trimIndent()
}
