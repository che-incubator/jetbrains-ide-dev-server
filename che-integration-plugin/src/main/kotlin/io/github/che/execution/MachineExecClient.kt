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
package io.github.che.execution

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.thisLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages remote Devfile command execution through the machine-exec WebSocket API.
 *
 * Creates remote processes, attaches to their output streams, forwards standard
 * output and error messages, handles process termination, and supports remote
 * interruption.
 *
 * Uses a unique exit marker to capture the actual shell exit code because
 * machine-exec exit notifications do not consistently provide one.
 *
 * The client also handles WebSocket lifecycle management, output buffering,
 * JSON-RPC communication, and resource cleanup.
 *
 * @property output Callback invoked when remote process output is received.
 * @property error Callback invoked when remote process error output is received.
 * Defaults to [output] when no separate error callback is supplied.
 * @property onExit Callback invoked when the remote process termination is reported.
 * Receives the process exit code.
 */
class MachineExecClient(
    private val output: (String) -> Unit,
    private val error: (String) -> Unit = output,
    private val onExit: (Int) -> Unit = {}
) {
    companion object {
        private const val CREATE_TIMEOUT_SECONDS = 15L
        private const val DEFAULT_PORT = 3333
    }

    private val mapper = ObjectMapper()
    private val port = System.getenv("MACHINE_EXEC_PORT")?.toIntOrNull() ?: DEFAULT_PORT
    private val wsBaseUrl = "ws://127.0.0.1:$port"
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val requestIds = AtomicInteger(1)
    private val stopped = AtomicBoolean(false)
    private val exitReported = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private val remoteExitCode = AtomicInteger(-1)
    private val marker = "__CHE_EXEC_EXIT_${UUID.randomUUID().toString().replace("-", "")}__"
    private val outputLock = Any()
    private val outputTail = StringBuilder()
    @Volatile private var connectSocket: WebSocket? = null
    @Volatile private var attachSocket: WebSocket? = null
    @Volatile private var executionId: Int? = null
    @Volatile private var createLatch: CountDownLatch? = null

    /**
     * Creates a remote process for the specified Devfile command and attaches
     * to its output stream.
     *
     * Sends a JSON-RPC create request to machine-exec with the component,
     * command, working directory, and process execution settings.
     *
     * Wraps the command in a shell expression that prints a unique exit marker
     * containing the actual command exit code. Once the process ID is received,
     * establishes an attachment WebSocket to stream the process output.
     *
     * Returns after the attachment connection has been initiated.
     *
     * @param commandLine Shell command to execute in the remote component.
     * @param component DevWorkspace component in which the process should run.
     * @param workingDir Optional working directory for remote command execution.
     * @throws IllegalArgumentException if the command line or component is blank.
     * @throws IllegalStateException if execution was cancelled, process creation
     * fails, the response is invalid, or the creation request times out.
     */
    fun start(commandLine: String, component: String, workingDir: String = "") {
        require(commandLine.isNotBlank()) { "Command line cannot be empty" }
        require(component.isNotBlank()) { "Devfile component cannot be empty" }
        check(!stopped.get()) { "Execution was cancelled" }

        val latch = CountDownLatch(1)
        createLatch = latch
        val createError = AtomicReference<String?>(null)
        val requestId = requestIds.getAndIncrement()

        // Run the Devfile command in a subshell and print an unambiguous exit marker.
        // machine-exec's onExecExit notification does not consistently carry an exit code.
        val wrappedCommand =
            "( $commandLine ); __che_status=$?; printf '\\n%s:%s\\n' '$marker' \"\$__che_status\"; exit \"\$__che_status\""
        val params = mapper.createObjectNode().apply {
            putObject("identifier").put("machineName", component)
            putArray("cmd").add("/bin/sh").add("-c").add(wrappedCommand)
            put("type", "process")
            put("tty", true)
            if (workingDir.isNotBlank()) put("cwd", workingDir)
        }
        val rpc = mapper.createObjectNode().apply {
            put("jsonrpc", "2.0")
            put("method", "create")
            put("id", requestId)
            set<JsonNode>("params", params)
        }

        val request = Request.Builder().url("$wsBaseUrl/connect").build()
        connectSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (stopped.get()) {
                    webSocket.close(1000, "Cancelled")
                    latch.countDown()
                    return
                }

                if (!webSocket.send(mapper.writeValueAsString(rpc))) {
                    createError.set("Could not send machine-exec create request")
                    latch.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {

                val json = try {
                    mapper.readTree(text)
                } catch (t: Throwable) {
                    createError.compareAndSet(
                        null,
                        "Invalid machine-exec JSON response: ${t.message}. Message: $text"
                    )
                    latch.countDown()
                    return
                }

                // Handle asynchronous process notifications.
                when (json["method"]?.asText()) {
                    "onExecExit" -> {
                        val eventId = json["params"]?.get("id")?.asInt()

                        if (eventId == executionId) {
                            val eventCode = json["params"]?.let { params ->
                                params["exitCode"]?.asInt()
                                    ?: params["code"]?.asInt()
                            }

                            handleRemoteExit(eventCode)
                        }
                        return
                    }

                    "onExecError" -> {
                        val eventId = json["params"]?.get("id")?.asInt()

                        if (eventId == executionId) {
                            val detail = json["params"]?.get("stack")?.asText() ?: text

                            thisLogger().warn("Machine-exec process event: $detail")

                            val eventExitCode = Regex(
                                """exit code\s+(\d+)""",
                                RegexOption.IGNORE_CASE
                            ).find(detail)?.groupValues?.get(1)?.toIntOrNull()

                            val exitCode = remoteExitCode.get().takeIf { it >= 0 }
                                ?: eventExitCode
                                ?: 1

                            reportExit(exitCode)
                        }
                        return
                    }
                }

                // Only accept the JSON-RPC response for this create request.
                val responseId = json["id"]
                    ?.takeIf { it.isIntegralNumber }
                    ?.asLong()

                if (responseId != requestId.toLong()) {
                    return
                }

                try {
                    if (!json.has("jsonrpc") || json["jsonrpc"].asText() != "2.0") {
                        createError.set("Invalid JSON-RPC response: $text")
                        return
                    }

                    if (json.has("error") && !json["error"].isNull) {
                        createError.set("Machine-exec create failed: ${json["error"]}")
                        return
                    }

                    val result = json["result"]

                    // PR #121 expects the result to be a numeric attach/process ID.
                    if (result == null || !result.isIntegralNumber) {
                        createError.set(
                            "Expected numeric machine-exec result, received: $text"
                        )
                        return
                    }

                    val processId = result.asInt()

                    if (processId <= 0) {
                        createError.set("Invalid machine-exec process ID: $processId")
                        return
                    }

                    executionId = processId

                } catch (t: Throwable) {
                    createError.set("Unable to process create response: ${t.message}")
                } finally {
                    latch.countDown()
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?
            ) {
                if (!stopped.get() && !exitReported.get()) {
                    thisLogger().warn(
                        "Machine-exec attach connection closed: ${t.message ?: "unknown error"}"
                    )

                    handleRemoteExit(
                        remoteExitCode.get().takeIf { it >= 0 }
                    )
                }
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String
            ) {
                thisLogger().warn(
                    "Machine-exec attach socket closed: code=$code, reason=$reason"
                )

                val exitCode = remoteExitCode.get()
                if (exitCode >= 0) {
                    handleRemoteExit(exitCode)
                } else {
                    thisLogger().warn(
                        "No exit marker received; remote process termination is unconfirmed"
                    )
                }
            }
        })

        if (!latch.await(CREATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            connectSocket?.cancel()
            throw IllegalStateException("Timed out waiting for machine-exec create response")
        }
        check(!stopped.get()) { "Execution was cancelled" }
        createError.get()?.let { throw IllegalStateException(it) }
        val processId = executionId ?: throw IllegalStateException("machine-exec did not return a process ID")
        attach(processId)
    }

    /**
     * Establishes a WebSocket attachment to the specified remote process.
     *
     * Connects to the machine-exec attach endpoint and registers listeners
     * for process output, stream closure, and connection failures.
     *
     * If execution has already been cancelled when the attachment opens,
     * sends an interrupt byte and closes the connection.
     *
     * @param processId Identifier of the remote process returned by machine-exec.
     */
    private fun attach(processId: Int) {
        val request = Request.Builder().url("$wsBaseUrl/attach/$processId").build()
        attachSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (stopped.get()) {
                    webSocket.send("\u0003")
                    webSocket.close(1000, "Cancelled")
                }
            }

            /** Forwards received text output to the exit-marker processing logic. */
            override fun onMessage(webSocket: WebSocket, text: String) = consumeOutput(text)

            /** Decodes received binary output and forwards it to the output processing logic. */
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = consumeOutput(bytes.utf8())

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!exitReported.get()) {
                    val parsed = remoteExitCode.get()

                    if (parsed < 0) {
                        thisLogger().warn(
                            "Attach stream closed without exit marker " +
                                    "(code=$code, reason=$reason)"
                        )
                    }

                    handleRemoteExit(parsed.takeIf { it >= 0 })
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!stopped.get()) {

                    val exitCode = remoteExitCode.get().takeIf { it >= 0 }

                    if (exitCode != 0 && exitCode != 130) {
                        error("Machine-exec attach failed: ${t.message ?: "unknown error"}${response?.let { " (HTTP ${it.code})" } ?: ""}\n")
                    }

                    handleRemoteExit(
                        remoteExitCode.get().takeIf { it >= 0 }
                    )
                }
            }
        })
    }

    /**
     * Processes remote process output while detecting the unique exit marker.
     *
     * Buffers incoming output chunks to handle markers split across multiple
     * WebSocket frames. Normal process output is forwarded through [output],
     * while the exit marker is consumed internally and its exit code is stored
     * in [remoteExitCode].
     *
     * @param chunk Text received from the remote process attachment stream.
     */
    private fun consumeOutput(chunk: String) {
        synchronized(outputLock) {
            outputTail.append(chunk)

            val all = outputTail.toString()
            val regex = Regex(Regex.escape(marker) + ":(-?\\d+)")
            val match = regex.find(all)

            if (match != null) {
                // Send command output before the exit marker.
                if (match.range.first > 0) {
                    output(all.take(match.range.first))
                }

                val exitCode = match.groupValues[1].toIntOrNull() ?: 1
                remoteExitCode.set(exitCode)

                thisLogger().info("Remote command exit marker received: $exitCode")

                outputTail.setLength(0)
                return
            }

            // If the marker has started but its complete value
            // has not arrived, retain it until the next frame.
            val markerIndex = outputTail.indexOf(marker)

            if (markerIndex >= 0) {
                if (markerIndex > 0) {
                    output(outputTail.substring(0, markerIndex))
                    outputTail.delete(0, markerIndex)
                }
                return
            }

            // Retain only a suffix that could be the beginning
            // of the exit marker.
            var keepLength = minOf(marker.length - 1, outputTail.length)

            while (keepLength > 0 &&
                !outputTail.endsWith(marker.take(keepLength))
            ) {
                keepLength--
            }

            val flushLength = outputTail.length - keepLength

            if (flushLength > 0) {
                output(outputTail.substring(0, flushLength))
                outputTail.delete(0, flushLength)
            }
        }
    }

    /**
     * Flushes any remaining buffered process output to the output callback.
     *
     * Used when the remote process attachment is closed so that trailing
     * output is not lost.
     */
    private fun flushOutputTail() {
        synchronized(outputLock) {
            if (outputTail.isNotEmpty()) output(outputTail.toString())
            outputTail.setLength(0)
        }
    }

    /**
     * Reports remote process termination exactly once.
     *
     * Invokes the [onExit] callback with the resolved exit code and closes
     * the process attachment and connection WebSockets.
     *
     * @param code Exit code reported for the remote process.
     */
    private fun reportExit(code: Int) {
        if (!exitReported.compareAndSet(false, true)) return

        thisLogger().info("Remote Devfile process terminated with exit code: $code")

        onExit(code)

        attachSocket?.close(1000, "Process terminated")
        connectSocket?.close(1000, "Process terminated")
    }

    /**
     * Requests interruption of the remote Devfile process.
     *
     * Sends the Ctrl+C interrupt byte (`\u0003`) through the process attachment
     * WebSocket. The stopped flag prevents duplicate interruption requests.
     *
     * Does not immediately report process termination; the remote process
     * lifecycle callbacks remain responsible for confirming termination.
     */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return

        thisLogger().info("Sending interrupt to remote Devfile process...")

        createLatch?.countDown()

        try {
            attachSocket?.send("\u0003")
        } catch (t: Throwable) {
            thisLogger().warn(
                "Failed to send interrupt to remote Devfile process",
                t
            )
        }
    }

    /**
     * Resolves the final exit code and handles remote process termination.
     *
     * Prefers the exit code parsed from the command's exit marker, then uses
     * the exit code supplied by the machine-exec event. If execution was
     * stopped or no exit code is available, uses the fallback exit code `1`.
     *
     * Flushes buffered output before reporting termination.
     *
     * @param eventCode Optional exit code supplied by a machine-exec event.
     */
    private fun handleRemoteExit(eventCode: Int? = null) {
        flushOutputTail()

        val parsedCode = remoteExitCode.get()

        val exitCode = when {
            stopped.get() -> 1
            parsedCode >= 0 -> parsedCode
            eventCode != null -> eventCode
            else -> 1
        }

        reportExit(exitCode)
    }

    /**
     * Releases WebSocket and HTTP resources owned by this client.
     *
     * Closes active WebSocket connections, shuts down the OkHttp dispatcher
     * executor, and evicts all connections from the connection pool.
     *
     * Disposal is performed only once.
     */
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        attachSocket?.close(1000, "Execution completed")
        connectSocket?.close(1000, "Execution completed")
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
