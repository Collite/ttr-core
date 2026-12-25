// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader

/** CIB seven in a class loader of its own, with stand-ins for what the automation service provides to a process. */
internal class WorkflowEngine : AutoCloseable {
    private val loader =
        URLClassLoader(
            checkNotNull(System.getProperty("workflow.embedded.classpath"))
                .split(File.pathSeparator)
                .map { File(it).toURI().toURL() }
                .toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        )

    /**
     * Runs the first of [files] (process key to file) to its end and answers what happened. [answers] holds what a step
     * comes to, by its path: `ok` when it is not there, `failed`, `end`, `wait` or `branch <name>`; `<path> completed` is
     * what a completion brings. [sets] holds the number of rounds, [called] the process a `do` runs. At [stopAt] the
     * deadline passes.
     */
    fun run(
        files: Map<String, String>,
        answers: Map<String, String> = emptyMap(),
        sets: Map<String, Int> = emptyMap(),
        called: Map<String, String> = emptyMap(),
        completion: String = "late",
        stopAt: String? = null,
    ): List<String> {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            val bindings =
                mapOf(
                    "files" to files,
                    "key" to files.keys.first(),
                    "answers" to answers,
                    "sets" to sets,
                    "called" to called,
                    "completion" to completion,
                    "stopAt" to stopAt,
                )
            val bindingClass = loader.loadClass("groovy.lang.Binding")
            val binding = bindingClass.getConstructor(Map::class.java).newInstance(LinkedHashMap(bindings))
            val shellClass = loader.loadClass("groovy.lang.GroovyShell")
            val shell = shellClass.getConstructor(ClassLoader::class.java, bindingClass).newInstance(loader, binding)
            val script = javaClass.getResource("/workflow-engine.groovy")!!.readText()
            val trace = shellClass.getMethod("evaluate", String::class.java).invoke(shell, script) as List<*>
            return trace.map { it as String }
        } catch (error: InvocationTargetException) {
            // Written out before the class loader closes.
            throw AssertionError(error.targetException.stackTraceToString())
        } finally {
            thread.contextClassLoader = previous
        }
    }

    override fun close() = loader.close()
}
