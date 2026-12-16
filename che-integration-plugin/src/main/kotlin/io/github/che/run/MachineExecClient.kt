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
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.diagnostic.logger
import io.github.che.Json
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs a Devfile command in a container through machine-exec.
 *
 * Protocol: a `create` JSON-RPC request on `/connect` returns the process id,
 * then the command output streams from `/attach/<id>`. The attach stream does
 * not carry an exit status, so once it closes a `check` JSON-RPC request is
 * sent back over the still open create socket. When machine-exec cannot report
 * a status - timeout, error response, unparseable result - [EXIT_STATUS_UNKNOWN]
 * is reported after an explicit console message; a success code is never
 * fabricated.
 *
 * Interactive commands are not supported: stdin is never forwarded to
 * machine-exec, so a command reading from stdin sees EOF instead of user input.
 *
 * Sockets are closed on every terminal transition. The HTTP client is shared by
 * all instances (per OkHttp's own guidance) and is never shut down by
 * [dispose].
 */
internal class MachineExecClient(
    private val output: (String) -> Unit,
    private val onExit: (Int) -> Unit = {}
) {

    companion object {
        private val LOG = logger<MachineExecClient>()

        /**
         * Reported when machine-exec did not disclose the process exit status.
         * It is not a real exit code; the console says so explicitly.
         */
        internal const val EXIT_STATUS_UNKNOWN = -1

        private const val STOPPED_EXIT_CODE = 130

        private const val CREATE_TIMEOUT_SECONDS = 15L

        private const val ATTACH_TIMEOUT_SECONDS = 10L

        private const val CHECK_TIMEOUT_SECONDS = 5L

        private const val NORMAL_CLOSE_CODE = 1000

        private const val INTERRUPT_BYTE = "\u0003"

        internal const val UNKNOWN_EXIT_MESSAGE =
            "Exit status unknown (machine-exec did not report it)\n"

        /**
         * One client for the whole plugin: OkHttp pools connections and threads
         * and recommends sharing a single instance.
         *
         * A zero read timeout keeps the never-idle websockets alive.
         */
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }

        /**
         * Evaluated lazily so a misconfigured port fails on first use with an
         * actionable message, not while loading the class.
         */
        private val machineExecPort: String by lazy {
            MachineExecRequests.port()
        }

        private val baseUrl: String by lazy {
            MachineExecRequests.baseUrl(machineExecPort)
        }

        private val connectUrl: String by lazy {
            MachineExecRequests.connectUrl(machineExecPort)
        }

        private fun describeFailure(
            fallback: String,
            t: Throwable,
            response: Response?
        ): String {
            val message = t.message ?: fallback
            return response
                ?.let { "$message (HTTP ${it.code}: ${it.message})" }
                ?: message
        }
    }

    private val mapper = Json.mapper

    private val requestId = AtomicInteger(1)
    private val stopped = AtomicBoolean(false)
    private val exitReported = AtomicBoolean(false)

    /**
     * Set as soon as the client tears its sockets down itself, so listener
     * callbacks triggered by that teardown stay silent.
     */
    @Volatile
    private var terminating = false

    @Volatile
    private var createSocket: WebSocket? = null

    @Volatile
    private var attachSocket: WebSocket? = null

    @Volatile
    private var executionId: Int? = null

    /**
     * Released when the attach socket opens or terminates, bounding the wait
     * for the attach phase.
     */
    @Volatile
    private var attachLatch: CountDownLatch? = null

    /**
     * State of an in-flight `check` request; the create socket is the only
     * channel that carries its response.
     */
    @Volatile
    private var checkLatch: CountDownLatch? = null

    @Volatile
    private var pendingCheckId: Int? = null

    @Volatile
    private var checkResponse: JsonNode? = null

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

        val id = requestId.getAndIncrement()
        val rpcRequest = MachineExecRequests.createRequest(
            id,
            commandLine,
            component,
            workingDir
        )
        val createError = AtomicReference<String?>(null)
        val responseLatch = CountDownLatch(1)

        LOG.info("Connecting to machine-exec: $connectUrl")

        createSocket = http.newWebSocket(
            connectRequest(),
            CreateListener(rpcRequest, id, createError, responseLatch)
        )

        val processId = try {
            awaitCreateResponse(responseLatch, createError)
        } catch (e: Exception) {
            closeSockets("Create failed", abort = true)

            if (stopped.get()) {
                LOG.debug("machine-exec create aborted by stop()")
                return
            }

            throw e
        }

        if (stopped.get()) {
            LOG.debug("machine-exec create completed after stop(), not attaching")
            return
        }

        output("Created machine-exec process: $processId\n")

        attach(processId)
    }

    private fun connectRequest(): Request =
        Request.Builder()
            .url(connectUrl)
            .build()

    private fun awaitCreateResponse(
        responseLatch: CountDownLatch,
        createError: AtomicReference<String?>
    ): Int {
        if (!responseLatch.await(
                CREATE_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
        ) {
            throw IllegalStateException(
                "Timed out waiting for machine-exec create response"
            )
        }

        createError.get()?.let {
            throw IllegalStateException(
                "Unable to start Devfile command: $it"
            )
        }

        return executionId
            ?: throw IllegalStateException(
                "Machine-exec did not return an execution ID"
            )
    }

    private fun attach(processId: Int) {
        LOG.info("Attaching to machine-exec process: $processId")

        val request = Request.Builder()
            .url(MachineExecRequests.attachUrl(processId, machineExecPort))
            .build()

        val opened = CountDownLatch(1)
        attachLatch = opened

        attachSocket = http.newWebSocket(
            request,
            AttachListener(processId, opened)
        )

        val attached = try {
            opened.await(ATTACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (stopped.get()) {
            return
        }

        if (!attached) {
            LOG.warn("Timed out waiting for machine-exec to attach to $processId")

            outputIfRunning(
                "\nTimed out waiting for machine-exec to attach to " +
                    "process $processId\n"
            )
            reportExit(1, abort = true)
        }
    }

    private fun outputIfRunning(text: String) {
        if (stopped.get()) {
            return
        }

        output(text)
    }

    private fun reportExitIfRunning(exitCode: Int) {
        if (stopped.get()) {
            return
        }

        reportExit(exitCode)
    }

    /**
     * The single terminal transition: closes the sockets and notifies the
     * caller exactly once.
     */
    private fun reportExit(exitCode: Int, abort: Boolean = false) {
        if (!exitReported.compareAndSet(false, true)) {
            return
        }

        closeSockets("Execution finished", abort)
        onExit(exitCode)
    }

    fun stop() {
        if (exitReported.get()) {
            return
        }

        if (!stopped.compareAndSet(false, true)) {
            return
        }

        output("\nStopping process...\n")
        output("Stop requested; the remote process may still be running\n")

        // A control byte on a non-pty stdin is not SIGINT: machine-exec may
        // keep the remote process alive, hence the message above.
        attachSocket?.send(INTERRUPT_BYTE.encodeUtf8())

        // Releases a pending attach wait and, through the socket listeners,
        // a pending create wait.
        attachLatch?.countDown()

        // Cancelling releases sockets that are still connecting; close() on
        // a socket that never opened is only processed once it opens.
        reportExit(STOPPED_EXIT_CODE, abort = true)
    }

    /**
     * Releases the WebSockets without sending Ctrl+C. The shared HTTP client is
     * intentionally left running.
     */
    fun dispose() {
        closeSockets("Execution completed")
    }

    private fun closeSockets(reason: String, abort: Boolean = false) {
        terminating = true
        closeSocket(attachSocket, reason, abort)
        closeSocket(createSocket, reason, abort)
    }

    private fun closeSocket(socket: WebSocket?, reason: String, abort: Boolean) {
        if (socket == null) {
            return
        }

        try {
            if (abort) {
                socket.cancel()
            } else {
                socket.close(NORMAL_CLOSE_CODE, reason)
            }
        } catch (e: Exception) {
            LOG.debug("Unable to close machine-exec WebSocket", e)
        }
    }

    /**
     * Resolves the real exit status in the background: the blocking `check`
     * round trip must not occupy the OkHttp dispatcher thread that delivered
     * the attach close.
     */
    private fun resolveExitStatusAsync() {
        val resolver = Thread(
            { reportCheckedExitStatus() },
            "machine-exec-exit-resolver"
        )
        resolver.isDaemon = true
        resolver.start()
    }

    private fun reportCheckedExitStatus() {
        val status = requestExitStatus()

        if (stopped.get() || exitReported.get()) {
            return
        }

        status?.let {
            reportExit(it)
            return
        }

        outputIfRunning(UNKNOWN_EXIT_MESSAGE)
        reportExit(EXIT_STATUS_UNKNOWN)
    }

    /**
     * Asks machine-exec for the process status over the create socket.
     *
     * @return the status, or `null` when it cannot be determined.
     */
    private fun requestExitStatus(): Int? {
        val socket = createSocket ?: return null
        val processId = executionId ?: return null

        val id = requestId.getAndIncrement()
        val latch = CountDownLatch(1)

        checkResponse = null
        pendingCheckId = id
        checkLatch = latch

        val payload = try {
            mapper.writeValueAsString(
                MachineExecRequests.checkRequest(id, processId)
            )
        } catch (e: Exception) {
            LOG.warn("Unable to build the machine-exec check request", e)
            return null
        }

        LOG.debug("Sending machine-exec check request for process $processId")

        if (!socket.send(payload)) {
            LOG.warn("Unable to send the machine-exec check request")
            return null
        }

        val received = try {
            latch.await(CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!received) {
            LOG.warn("Timed out waiting for the machine-exec check response")
            return null
        }

        val response = checkResponse ?: return null

        return MachineExecResponses.checkedStatus(response, id)
    }

    /**
     * Sends the create request once the connection is open, publishes the
     * created process id through [MachineExecClient.executionId] and serves
     * the responses to the `check` requests.
     */
    private inner class CreateListener(
        private val rpcRequest: ObjectNode,
        private val requestId: Int,
        private val createError: AtomicReference<String?>,
        private val responseLatch: CountDownLatch
    ) : WebSocketListener() {

        override fun onOpen(
            webSocket: WebSocket,
            response: Response
        ) {
            outputIfRunning("Machine-exec connection established\n")

            val payload = mapper.writeValueAsString(rpcRequest)

            // Expansions may contain secrets; keep payloads out of idea.log.
            LOG.debug("Sending machine-exec create request: $payload")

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
            LOG.debug("Machine-exec response: $text")

            val json = jsonOrNull(text) ?: return

            if (handleCheckResponse(json)) {
                return
            }

            handleCreateResponse(json)
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?
        ) {
            val error =
                describeFailure("Machine-exec WebSocket failed", t, response)

            if (executionId == null) {
                createError.compareAndSet(null, error)
            }

            if (stopped.get() || terminating) {
                LOG.debug("Machine-exec connection cancelled: $error")
            } else {
                LOG.error("Machine-exec connection failed: $error", t)
            }

            releaseWaits()
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String
        ) {
            if (executionId == null && !terminating) {
                createError.compareAndSet(
                    null,
                    "Machine-exec connection closed before create response: " +
                        "$code $reason"
                )
            }

            // Always release: this is what unblocks start() when stop()
            // cancels the socket during the create wait.
            releaseWaits()
        }

        private fun releaseWaits() {
            responseLatch.countDown()
            checkLatch?.countDown()
        }

        private fun handleCheckResponse(json: JsonNode): Boolean {
            val pending = pendingCheckId ?: return false
            if (!MachineExecResponses.matchesId(json, pending)) {
                return false
            }

            checkResponse = json
            checkLatch?.countDown()

            return true
        }

        private fun handleCreateResponse(json: JsonNode) {
            if (!MachineExecResponses.matchesId(json, requestId)) {
                return
            }

            val error = MachineExecResponses.errorMessage(json)
            val processId =
                MachineExecResponses.createdProcessId(json, requestId)

            if (error != null) {
                createError.set(error)
            } else if (processId == null) {
                createError.set(
                    "Machine-exec returned an invalid execution ID: " +
                        "${json["result"]}"
                )
            } else {
                executionId = processId
            }

            responseLatch.countDown()
        }

        private fun jsonOrNull(text: String): JsonNode? =
            try {
                mapper.readTree(text)
            } catch (e: Exception) {
                LOG.warn(
                    "Unable to parse machine-exec response",
                    e
                )
                null
            }
    }

    /**
     * Streams the output of the attached process and resolves its exit status
     * once the stream terminates.
     */
    private inner class AttachListener(
        private val processId: Int,
        private val opened: CountDownLatch
    ) : WebSocketListener() {

        override fun onOpen(
            webSocket: WebSocket,
            response: Response
        ) {
            opened.countDown()

            outputIfRunning("Attached to process $processId\n")
        }

        override fun onMessage(
            webSocket: WebSocket,
            bytes: ByteString
        ) {
            outputIfRunning(bytes.utf8())
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String
        ) {
            outputIfRunning(text)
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
            opened.countDown()

            LOG.info(
                "Machine-exec attach closed: $code $reason"
            )

            if (stopped.get() || exitReported.get() || terminating) {
                return
            }

            resolveExitStatusAsync()
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?
        ) {
            opened.countDown()

            val error = describeFailure("Unknown attach error", t, response)

            if (stopped.get() || terminating) {
                LOG.debug("Machine-exec attach cancelled: $error")
                return
            }

            LOG.error("Machine-exec attach failed: $error", t)

            outputIfRunning("\nMachine-exec attach failed: $error\n")
            reportExitIfRunning(1)
        }
    }
}
