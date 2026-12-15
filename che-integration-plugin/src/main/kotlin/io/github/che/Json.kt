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
package io.github.che

import com.fasterxml.jackson.databind.Module
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.diagnostic.thisLogger

/**
 * The plugin's shared Jackson [ObjectMapper].
 *
 * One mapper is enough: after configuration an [ObjectMapper] is thread-safe
 * for reads and writes, and creating it (including the Kotlin module lookup
 * below) is the expensive part. Creating one per service instance repeats that
 * work on every call.
 *
 * The Kotlin module is resolved reflectively so a missing or mismatched module
 * degrades to plain Jackson instead of failing plugin startup.
 */
object Json {

    /**
     * Created on first use and shared for the lifetime of the plugin.
     */
    val mapper: ObjectMapper by lazy { createObjectMapper() }

    private fun createObjectMapper(): ObjectMapper {
        val mapper = ObjectMapper()
        try {
            // avoid jackson instantiation issues
            val moduleClass = Class.forName(
                "com.fasterxml.jackson.module.kotlin.KotlinModule"
            )
            mapper.registerModule(
                moduleClass.getDeclaredConstructor().newInstance() as Module
            )
        } catch (e: Exception) {
            thisLogger().warn(
                "Could not register Kotlin Jackson module, continuing without it", e
            )
        }
        return mapper
    }
}
