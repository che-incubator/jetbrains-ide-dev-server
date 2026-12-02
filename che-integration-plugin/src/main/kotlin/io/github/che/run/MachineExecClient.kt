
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
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.logger
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MachineExecClient(
    private val output: (String) -> Unit,
    private val onExit: (Int) -> Unit = {}
) {

    companion object {
        private val LOG = logger<MachineExecClient>()

        private val machineExecPort =
            System.getenv("MACHINE_EXEC_PORT") ?: "3333"

        private val baseUrl = "http://127.0.0.1:$machineExecPort"

        private val connectUrl =
            baseUrl.replaceFirst("http://", "ws://") + "/connect"

        private val attachUrl =
            baseUrl.replaceFirst("http://", "ws://") + "/attach"

        private const val CREATE_TIMEOUT_SECONDS = 15L
    }

    private val mapper = ObjectMapper()

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val requestId = AtomicInteger(1)
    private val stopped = AtomicBoolean(false)
    private val exitReported = AtomicBoolean(false)

    @Volatile
    private var createSocket: WebSocket? = null

    @Volatile
    private var attachSocket: WebSocket? = null

    @Volatile
    private var executionId: Int? = null

    fun start(
        commandLine: String,
        component: String,
        workingDir: String? = null
    ) {
        require(commandLine.isNotBlank()) {
            "Command line cannot be empty"
        }

        require(component.isNotBlank()) {
            "Devfile component cannot be empty"
        }

        output("Connecting to machine-exec at $baseUrl\n")

        val command = if (workingDir.isNullOrBlank()) {
            commandLine
        } else {
            "cd '${workingDir.replace("'", "'\\''")}' && $commandLine"
        }

        val id = requestId.getAndIncrement()
        val responseLatch = CountDownLatch(1)

        val createError = java.util.concurrent.atomic.AtomicReference<String?>(null)

        val params = mapper.createObjectNode().apply {
            putArray("cmd")
                .add("/bin/sh")
                .add("-c")
                .add(command)

            put("type", "process")
            put("container", component)
        }

        val rpcRequest = mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("method", "create")
            put("id", id)
            set<JsonNode>("params", params)
        }

        val request = Request.Builder()
            .url(connectUrl)
            .build()

        LOG.info("Connecting to machine-exec: $connectUrl")

        createSocket = http.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response
                ) {
                    output("Machine-exec connection established\n")

                    val payload = mapper.writeValueAsString(rpcRequest)

                    LOG.info("Sending machine-exec create request: $payload")

                    if (!webSocket.send(payload)) {
                        createError.set(
                            "Failed to send machine-exec create request"
                        )
                        responseLatch.countDown()
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    LOG.info("Machine-exec response: $text")

                    try {
                        val json = mapper.readTree(text)

                        if (json["id"]?.asInt() == id) {
                            if (json.has("error")) {
                                createError.set(
                                    json["error"].toString()
                                )
                            } else {
                                val result = json["result"]

                                if (result == null || result.isNull) {
                                    createError.set(
                                        "Machine-exec returned an empty result"
                                    )
                                } else {
                                    val processId = result.asInt(-1)

                                    if (processId < 0) {
                                        createError.set(
                                            "Invalid machine-exec execution ID: $result"
                                        )
                                    } else {
                                        executionId = processId
                                    }
                                }
                            }

                            responseLatch.countDown()
                        }
                    } catch (e: Exception) {
                        LOG.warn(
                            "Unable to parse machine-exec response",
                            e
                        )
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    val error = buildString {
                        append(t.message ?: "Machine-exec WebSocket failed")

                        response?.let {
                            append(" (HTTP ${it.code}: ${it.message})")
                        }
                    }

                    createError.set(error)

                    LOG.error("Machine-exec connection failed: $error", t)

                    responseLatch.countDown()
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    if (executionId == null && !stopped.get()) {
                        createError.compareAndSet(
                            null,
                            "Machine-exec connection closed before create response: $code $reason"
                        )
                        responseLatch.countDown()
                    }
                }
            }
        )

        if (!responseLatch.await(
                CREATE_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
        ) {
            createSocket?.cancel()

            throw IllegalStateException(
                "Timed out waiting for machine-exec create response"
            )
        }

        createError.get()?.let {
            throw IllegalStateException(
                "Unable to start Devfile command: $it"
            )
        }

        val processId = executionId
            ?: throw IllegalStateException(
                "Machine-exec did not return an execution ID"
            )

        output("Created machine-exec process: $processId\n")

        attach(processId)
    }

    private fun attach(processId: Int) {
        val request = Request.Builder()
            .url("$attachUrl?id=$processId")
            .build()

        LOG.info("Attaching to machine-exec process: $processId")

        attachSocket = http.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response
                ) {
                    output("Attached to process $processId\n")
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    bytes: ByteString
                ) {
                    if (!stopped.get()) {
                        output(bytes.utf8())
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    if (!stopped.get()) {
                        output(text)
                    }
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    LOG.info(
                        "Machine-exec attach closed: $code $reason"
                    )

                    if (!stopped.get()) {
                        reportExit(0)
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    val error = buildString {
                        append(t.message ?: "Unknown attach error")

                        response?.let {
                            append(" (HTTP ${it.code}: ${it.message})")
                        }
                    }

                    LOG.error("Machine-exec attach failed: $error", t)

                    if (!stopped.get()) {
                        output("\nMachine-exec attach failed: $error\n")
                        reportExit(1)
                    }
                }
            }
        )
    }

    private fun reportExit(exitCode: Int) {
        if (exitReported.compareAndSet(false, true)) {
            onExit(exitCode)
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) {
            return
        }

        output("\nStopping process...\n")

        // Attempt to interrupt the attached process.
        attachSocket?.send("\u0003".encodeUtf8())

        attachSocket?.close(1000, "Stopped by user")
        createSocket?.close(1000, "Stopped by user")

        reportExit(130)
    }

    /**
     * Releases HTTP and WebSocket resources without sending Ctrl+C.
     */
    fun dispose() {
        attachSocket?.close(1000, "Execution completed")
        createSocket?.close(1000, "Execution completed")

        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
