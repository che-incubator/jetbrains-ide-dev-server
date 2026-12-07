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
import java.util.concurrent.atomic.AtomicReference

class DevfileRunProfileState(
    private val project: Project,
    private val commandId: String,
    private val commandLine: String,
    private val component: String,
    private val workingDir: String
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
            "Starting Devfile command '$commandId'\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        console.print(
            "Component: $component\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        console.print(
            "Working directory: ${workingDir.ifBlank { "(default)" }}\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        console.print(
            "Command: $commandLine\n\n",
            ConsoleViewContentType.NORMAL_OUTPUT
        )

        val clientRef = AtomicReference<MachineExecClient?>()

        handler.setStopAction {
            clientRef.get()?.stop()
        }

        val client = MachineExecClient(
            output = { text ->
                handler.stdout(text)
            },
            error = { text ->
                handler.stderr(text)
            },
            onExit = { exitCode ->
                handler.finish(exitCode)
                clientRef.get()?.dispose()
            }
        )

        clientRef.set(client)

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                client.start(commandLine, component, workingDir)
            } catch (t: Throwable) {
                thisLogger().error("Devfile execution failed", t)
                handler.stderr(
                    "\nDevfile execution failed: ${t.message}\n"
                )
                handler.finish(1)
                client.dispose()
            }
        }

        return DefaultExecutionResult(console, handler)
    }
}
