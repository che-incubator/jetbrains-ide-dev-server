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
package io.github.che.devworkspace

/**
 * Represents a Devfile command.
 *
 * @property id Command identifier.
 * @property label Optional display name.
 * @property commandLine Command to execute.
 * @property component Optional execution component.
 * @property workingDir Optional working directory.
 */
internal data class DevfileCommand(
    val id: String,
    val label: String?,
    val commandLine: String,
    val component: String?,
    val workingDir: String?
) {
    val displayName: String
        get() = label?.takeIf { it.isNotBlank() } ?: id
}
