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

import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.diagnostic.thisLogger
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class MachineExecProcessHandler : ProcessHandler() {

    private val terminated = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var stopAction: (() -> Unit)? = null

    fun setStopAction(action: () -> Unit) {
        stopAction = action
    }

    fun start() {
        startNotify()
    }

    fun stdout(text: String) {
        if (text.isNotEmpty() && !terminated.get()) {
            notifyTextAvailable(text, ProcessOutputTypes.STDOUT)
        }
    }

    fun stderr(text: String) {
        if (text.isNotEmpty() && !terminated.get()) {
            notifyTextAvailable(text, ProcessOutputTypes.STDERR)
        }
    }

    fun finish(exitCode: Int) {
        if (terminated.compareAndSet(false, true)) {
            notifyProcessTerminated(exitCode)
        }
    }

    override fun destroyProcessImpl() {
        requestRemoteStop()
    }

    override fun detachProcessImpl() {
        requestRemoteStop()
    }

    private fun requestRemoteStop() {
        if (terminated.get()) return

        if (!stopRequested.compareAndSet(false, true)) return

        thisLogger().info(
            "IntelliJ requested termination of remote Devfile process"
        )

        try {
            stopAction?.invoke()
                ?: thisLogger().warn("No remote stop action registered")
        } catch (t: Throwable) {
            thisLogger().error("Failed to request remote process termination", t)
            finish(1)
        }

        // Do not call finish() here.
        // Wait for MachineExecClient's onExit callback.
    }

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = null
}

