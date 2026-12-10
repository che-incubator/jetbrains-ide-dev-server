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
 * Bridges IntelliJ's process lifecycle with a remote Devfile process managed by machine-exec.
 *
 * Forwards remote output to the Run Console and IntelliJ stop requests to the remote process.
 * Reports termination only after machine-exec confirms the remote process exit.
 */
class MachineExecProcessHandler : ProcessHandler() {

    private val terminationReported = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var remoteStopAction: (() -> Unit)? = null

    /**
     * Registers the callback used to stop the remote process.
     *
     * @param action Remote stop callback.
     */
    fun setStopAction(action: () -> Unit) {
        remoteStopAction = action
    }

    /** Starts the process handler lifecycle. */
    fun start() {
        startNotify()
    }

    /**
     * Forwards remote standard output to the Run Console.
     *
     * @param text Standard output text.
     */
    fun stdout(text: String) {
        if (text.isNotEmpty() && !isProcessTerminated) {
            notifyTextAvailable(text, ProcessOutputTypes.STDOUT)
        }
    }

    /**
     * Forwards remote error output to the Run Console.
     *
     * @param text Standard error text.
     */
    fun stderr(text: String) {
        if (text.isNotEmpty() && !isProcessTerminated) {
            notifyTextAvailable(text, ProcessOutputTypes.STDERR)
        }
    }

    /**
     * Reports confirmed remote process termination to IntelliJ.
     *
     * @param exitCode Remote process exit code.
     */
    fun finish(exitCode: Int) {
        if (terminationReported.compareAndSet(false, true)) {
            thisLogger().info(
                "Remote Devfile process terminated. Exit code=$exitCode"
            )
            notifyProcessTerminated(exitCode)
        }
    }

    /** Forwards IntelliJ's destroy request to the remote process. */
    override fun destroyProcessImpl() {
        requestRemoteStop()
    }

    /** Forwards IntelliJ's detach request to the remote process. */
    override fun detachProcessImpl() {
        requestRemoteStop()
    }

    /**
     * Requests remote process termination at most once.
     *
     * The handler remains active until machine-exec confirms termination.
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

    /** Uses IntelliJ's normal destroy behavior by default. */
    override fun detachIsDefault(): Boolean = false

    /** Remote process input is not supported. */
    override fun getProcessInput(): OutputStream? = null
}
