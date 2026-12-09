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

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.diagnostic.thisLogger
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridges IntelliJ's process lifecycle with a remote Devfile process managed
 * by machine-exec.
 *
 * Extends IntelliJ's [ProcessHandler] to expose remote process output through
 * the Run Console and connect IntelliJ's Stop action to remote process
 * interruption.
 *
 * Process termination is reported to IntelliJ only after machine-exec confirms
 * the remote process exit. Stop requests are forwarded to the registered
 * remote stop action without immediately marking the process as terminated.
 *
 * Ensures that termination notifications and remote stop requests are
 * processed at most once.
 */
class MachineExecProcessHandler : ProcessHandler() {

    private val terminationReported = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    @Volatile
    private var remoteStopAction: (() -> Unit)? = null

    /**
     * Registers the action used to stop the remote process.
     *
     * The registered callback is invoked when IntelliJ requests process
     * termination through its Stop or detach actions.
     *
     * @param action Callback responsible for sending the remote stop request.
     */
    fun setStopAction(action: () -> Unit) {
        remoteStopAction = action
    }

    /**
     * Starts the IntelliJ ProcessHandler lifecycle.
     *
     * Notifies IntelliJ that the process handler has started and is ready
     * to receive process output and termination events.
     */
    fun start() {
        startNotify()
    }

    /**
     * Forwards standard output from the remote process to the IntelliJ Run Console.
     *
     * Ignores empty output and prevents additional output from being delivered
     * after the process has been marked as terminated.
     *
     * @param text Standard output received from the remote process.
     */
    fun stdout(text: String) {
        if (text.isNotEmpty() && !isProcessTerminated) {
            notifyTextAvailable(text, ProcessOutputTypes.STDOUT)
        }
    }

    /**
     * Forwards standard error output from the remote process to the IntelliJ Run Console.
     *
     * Ignores empty output and prevents additional output from being delivered
     * after the process has been marked as terminated.
     *
     * @param text Standard error output received from the remote process.
     */
    fun stderr(text: String) {
        if (text.isNotEmpty() && !isProcessTerminated) {
            notifyTextAvailable(text, ProcessOutputTypes.STDERR)
        }
    }

    /**
     * Reports confirmed remote process termination to IntelliJ.
     *
     * Logs the remote exit code and notifies IntelliJ that the process has
     * terminated. The termination notification is sent only once, even if
     * multiple exit events are received.
     *
     * @param exitCode Exit code reported by the remote process.
     */
    fun finish(exitCode: Int) {
        if (terminationReported.compareAndSet(false, true)) {
            thisLogger().info(
                "Remote Devfile process terminated. Exit code=$exitCode"
            )
            notifyProcessTerminated(exitCode)
        }
    }

    /**
     * Handles IntelliJ's request to destroy the process.
     *
     * Forwards the termination request to the remote machine-exec process
     * instead of attempting to terminate a local operating system process.
     */
    override fun destroyProcessImpl() {
        requestRemoteStop()
    }

    /**
     * Handles IntelliJ's request to detach from the process.
     *
     * Forwards the request to the remote process using the registered
     * remote stop action.
     */
    override fun detachProcessImpl() {
        requestRemoteStop()
    }

    /**
     * Sends a termination request to the remote Devfile process.
     *
     * Prevents duplicate stop requests, checks whether the process is already
     * terminated, and invokes the registered remote stop callback.
     *
     * If no stop action is registered or the callback fails, the failure
     * is logged.
     *
     * Does not call [notifyProcessTerminated] directly. The process remains
     * active until machine-exec confirms remote termination.
     */
    private fun requestRemoteStop() {
        if (isProcessTerminated) return
        if (!stopRequested.compareAndSet(false, true)) return

        thisLogger().info(
            "IntelliJ requested remote Devfile process termination"
        )

        val action = remoteStopAction

        if (action == null) {
            thisLogger().error(
                "Remote stop action has not been registered"
            )
            return
        }

        try {
            action.invoke()
        } catch (t: Throwable) {
            thisLogger().error(
                "Failed to request remote process termination",
                t
            )
        }

    }

    /**
     * Indicates that detaching is not the default process termination behavior.
     *
     * @return Always `false`, allowing IntelliJ to use the normal destroy
     * process behavior by default.
     */
    override fun detachIsDefault(): Boolean = false

    /**
     * Returns the input stream for the managed process.
     *
     * Remote process input is not exposed through this ProcessHandler.
     *
     * @return Always `null`, indicating that process input is unsupported.
     */
    override fun getProcessInput(): OutputStream? = null
}
