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
 * Executes Devfile commands in a remote DevWorkspace.
 *
 * @property project Associated IntelliJ project.
 * @property commandId Devfile command identifier.
 * @property commandLine Command to execute.
 * @property component Devfile execution component.
 * @property workingDir Remote working directory.
 * @property endpointProvider DevWorkspace endpoint provider.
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
     * Starts remote command execution and creates the execution result.
     *
     * @param executor Execution mode.
     * @param runner Program runner.
     * @return Execution result containing the console and process handler.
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
