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

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import io.kubernetes.client.util.generic.dynamic.DynamicKubernetesObject

/**
 * Generic type of the DevWorkspace object read from the API.
 *
 * The [TypeReference] captures the generic supertype so [ObjectMapper.readValue]
 * returns `Map<String, Any?>` without an unchecked cast.
 */
private val WORKSPACE_TYPE = object : TypeReference<Map<String, Any?>>() {}

/**
 * Reads the raw DevWorkspace object as an untyped map.
 */
internal fun ObjectMapper.readDevWorkspace(
    workspace: DynamicKubernetesObject
): Map<String, Any?> = readValue(workspace.raw.toString(), WORKSPACE_TYPE)
