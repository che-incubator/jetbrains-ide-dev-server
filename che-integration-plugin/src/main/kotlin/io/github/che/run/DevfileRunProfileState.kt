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
import java.util.concurrent.atomic.AtomicReference

class DevfileRunProfileState(
    private val project: Project,
    private val commandId: String,
    private val commandLine: String,
    private val component: String,
    private val workingDir: String,
    private val endpointProvider: DevWorkspaceEndpointProvider
) : RunProfileState {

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
        handler.start()

        console.print(
            "Executing task: devfile: '$commandId'\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        val clientRef = AtomicReference<MachineExecClient?>()

        val portNotifier = DevfilePortNotifier(
            project = project,
            component = component,
            endpointProvider = endpointProvider
        )

        handler.setStopAction {
            clientRef.get()?.stop()
        }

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
                portNotifier.clearAllPorts()
                clientRef.get()?.dispose()
                portNotifier.dispose()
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

                client.start(commandLine, component, workingDir)

            } catch (t: Throwable) {
                thisLogger().error(
                    "Devfile execution failed: $commandId",
                    t
                )

                handler.stderr(
                    "\nDevfile execution failed: ${t.message ?: t.javaClass.simpleName}\n"
                )

                handler.finish(1)
                client.dispose()
                portNotifier.dispose()
            }
        }

        return DefaultExecutionResult(console, handler)
    }
}
