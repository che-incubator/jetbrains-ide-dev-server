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

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import io.github.che.devworkspace.DevWorkspaceEndpointProvider
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the execution lifecycle of a Devfile command as an IntelliJ Run Configuration.
 *
 * Executes the configured command inside the remote DevWorkspace through
 * [MachineExecClient] and exposes its output through the IntelliJ Run Console.
 *
 * Handles process termination, remote command interruption, application port
 * detection, endpoint notifications, and resource cleanup.
 *
 * @property project IntelliJ project associated with the command execution.
 * @property commandId Unique identifier of the Devfile command being executed.
 * @property commandLine Shell command to execute inside the remote DevWorkspace.
 * @property component Devfile component in which the command should run.
 * @property workingDir Working directory used for remote command execution.
 * @property endpointProvider Provider responsible for retrieving DevWorkspace
 * endpoints and resolving their public URLs.
 */
class DevfileRunProfileState(
    private val project: Project,
    private val commandId: String,
    private val commandLine: String,
    private val component: String,
    private val workingDir: String,
    private val endpointProvider: DevWorkspaceEndpointProvider
) : RunProfileState {

    /**
     * Starts the Devfile command and creates the IntelliJ execution result.
     *
     * Initializes the process handler, Run Console, machine-exec client,
     * and port notifier. Connects process output to the console and port
     * detection service, and performs command execution asynchronously
     * on a background thread.
     *
     * Registers cleanup logic to release resources when the remote process
     * terminates or execution fails.
     *
     * @param executor Executor responsible for the requested execution mode.
     * @param runner Program runner initiating the execution.
     * @return The execution result containing the Run Console and process handler.
     */
    override fun execute(
        executor: Executor,
        runner: ProgramRunner<*>
    ): DefaultExecutionResult {

        val handler = MachineExecProcessHandler()

        val console: ConsoleView =
            TextConsoleBuilderFactory.getInstance()
                .createBuilder(project)
                .console

        console.attachToProcess(handler)

        val clientRef = AtomicReference<MachineExecClient?>()
        val cleanupStarted = AtomicBoolean(false)

        val portNotifier = DevfilePortNotifier(
            project = project,
            component = component,
            endpointProvider = endpointProvider
        )

        /**
         * Releases resources associated with the current command execution.
         *
         * Ensures cleanup is performed only once, clears tracked application
         * ports, disposes the port notifier, and disposes the machine-exec client
         * if it has been initialized.
         */
        fun cleanup() {
            if (!cleanupStarted.compareAndSet(false, true)) return

            portNotifier.clearAllPorts()
            portNotifier.dispose()
            clientRef.get()?.dispose()
        }

        handler.setStopAction {
            clientRef.get()?.stop()
                ?: thisLogger().warn(
                    "Stop requested before MachineExecClient was initialized"
                )
        }

        handler.start()

        console.print(
            "Executing task: devfile: '$commandId'\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        val client = MachineExecClient(
            output = { text ->
                handler.stdout(text)
                portNotifier.accept(text)
            },
            error = { text ->
                handler.stderr(text)
                portNotifier.accept(text)
            },
            onExit = { exitCode ->
                handler.stdout(
                    "\nThe terminal process terminated with exit code: $exitCode\n"
                )
                handler.finish(exitCode)
                cleanup()
            }
        )

        clientRef.set(client)

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                require(commandLine.isNotBlank()) {
                    "Devfile command line cannot be empty"
                }

                require(component.isNotBlank()) {
                    "Devfile component cannot be empty"
                }

                if (handler.isProcessTerminated) {
                    return@executeOnPooledThread
                }

                client.start(commandLine, component, workingDir)

            } catch (t: Throwable) {

                if (!handler.isProcessTerminated) {
                    thisLogger().error(
                        "Devfile execution failed: $commandId",
                        t
                    )

                    handler.stderr(
                        "\nDevfile execution failed: " +
                                "${t.message ?: t.javaClass.simpleName}\n"
                    )

                    handler.finish(1)
                }

                cleanup()
            }
        }

        return DefaultExecutionResult(console, handler)
    }
}
