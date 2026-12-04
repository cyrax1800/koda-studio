package org.kotlinlsp.actions

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.kotlinlsp.common.warn
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.URLClassLoader

object Formatting {
    private val format: Method? by lazy {
        val explicit = System.getProperty("kotlinlsp.formatter")
        val jars = if (explicit != null) {
            explicit.split(File.pathSeparatorChar).filter { it.isNotBlank() }.map(::File)
        } else {

            val libDir = File(Formatting::class.java.protectionDomain.codeSource.location.toURI()).parentFile
            File(libDir.parentFile, "formatter").listFiles { file -> file.extension == "jar" }?.toList().orEmpty()
        }
        if (jars.isEmpty()) {
            warn("No formatter found; Format Document is off")
            return@lazy null
        }
        val loader = URLClassLoader(jars.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
        loader.loadClass("org.kotlinlsp.formatter.KtlintFormatter").getMethod("format", String::class.java, String::class.java)
    }

    fun formatEdits(text: String, path: String): List<TextEdit> {
        val method = format ?: return emptyList()
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        val formatted = try {
            thread.contextClassLoader = method.declaringClass.classLoader
            method.invoke(null, text, path) as String
        } catch (e: InvocationTargetException) {

            warn("Format: ${e.targetException.message?.lineSequence()?.firstOrNull()}")
            return emptyList()
        } finally {
            thread.contextClassLoader = previous
        }
        return minimalEdit(text, formatted)
    }
}

fun minimalEdit(old: String, new: String): List<TextEdit> {
    if (old == new) return emptyList()
    var start = 0
    val shortest = minOf(old.length, new.length)
    while (start < shortest && old[start] == new[start]) start++
    var oldEnd = old.length
    var newEnd = new.length
    while (oldEnd > start && newEnd > start && old[oldEnd - 1] == new[newEnd - 1]) {
        oldEnd--
        newEnd--
    }
    return listOf(TextEdit(Range(positionOf(old, start), positionOf(old, oldEnd)), new.substring(start, newEnd)))
}

private fun positionOf(text: String, offset: Int): Position {
    var line = 0
    var lineStart = 0
    for (i in 0 until offset) if (text[i] == '\n') {
        line++
        lineStart = i + 1
    }
    return Position(line, offset - lineStart)
}
