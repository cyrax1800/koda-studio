package org.kotlinlsp.common

import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import java.net.URI
import java.nio.file.Paths

fun Position.toOffset(ktFile: PsiFile): Int {
    val document = ktFile.viewProvider.document
    if (document != null) {
        val textLength = document.textLength
        if (textLength == 0) return 0
        val lineCount = document.lineCount
        if (line < 0) return 0
        if (line >= lineCount) return textLength
        val lineStart = document.getLineStartOffset(line)
        val lineEnd = document.getLineEndOffset(line)
        val safeChar = character.coerceIn(0, (lineEnd - lineStart).coerceAtLeast(0))
        return (lineStart + safeChar).coerceIn(0, textLength)
    }
    val text = ktFile.text
    if (text.isEmpty()) return 0
    return StringUtil.lineColToOffset(text, line.coerceAtLeast(0), character.coerceAtLeast(0))
        .let { if (it < 0) text.length else it.coerceIn(0, text.length) }
}

fun TextRange.toLspRange(file: PsiFile): Range {
    val document = file.viewProvider.document
    if (document != null) {
        val maxOffset = document.textLength
        val safeStart = startOffset.coerceIn(0, maxOffset)
        val safeEnd = endOffset.coerceIn(safeStart, maxOffset)
        val startLine = document.getLineNumber(safeStart)
        val endLine = document.getLineNumber(safeEnd)
        return Range(
            Position(startLine, safeStart - document.getLineStartOffset(startLine)),
            Position(endLine, safeEnd - document.getLineStartOffset(endLine))
        )
    }
    val text = file.text
    val safeStart = startOffset.coerceIn(0, text.length)
    val safeEnd = endOffset.coerceIn(safeStart, text.length)
    val lineColumnStart = StringUtil.offsetToLineColumn(text, safeStart)
    val lineColumnEnd = StringUtil.offsetToLineColumn(text, safeEnd)
    return Range(
        Position(lineColumnStart.line, lineColumnStart.column),
        Position(lineColumnEnd.line, lineColumnEnd.column)
    )
}

fun getElementRange(ktFile: KtFile, element: KtElement): Range =
    element.textRange.toLspRange(ktFile)

fun Int.toLspPosition(ktFile: PsiFile): Position {
    val document = ktFile.viewProvider.document
    if (document != null) {
        val safeOffset = coerceIn(0, document.textLength)
        val line = document.getLineNumber(safeOffset)
        return Position(line, safeOffset - document.getLineStartOffset(line))
    }
    val text = ktFile.text
    val lineColumn = StringUtil.offsetToLineColumn(text, coerceIn(0, text.length))
    return Position(lineColumn.line, lineColumn.column)
}

fun String.normalizeUri(): String {
    return try {
        val uri = URI(this)
        if (uri.scheme == "file") {
            val raw = Paths.get(uri).toUri().toString()
            raw.fixWindowsFileUri()
        } else {
            this
        }
    } catch (e: Exception) {
        if (!any { it == ' ' }) info("normalizeUri failed on '$this', returning original. reason: ${e.message}")
        this
    }
}

fun String.uriToPath(): String {
    if (!startsWith("file:")) return this
    try {
        return Paths.get(URI(this)).toString()
    } catch (_: Exception) {
    }
    var raw = removePrefix("file://")
    if (WINDOWS_DRIVE_PREFIX.containsMatchIn(raw)) raw = raw.drop(1)
    return Paths.get(raw).toString()
}

private val WINDOWS_DRIVE_PREFIX = Regex("^/[A-Za-z]:")
private val WINDOWS_DRIVE_WITH_COLON = Regex("^[a-zA-Z]:/.*")
private val WINDOWS_DRIVE_NO_COLON = Regex("^[a-zA-Z]/.*")

private fun String.fixWindowsFileUri(): String {
    if (!startsWith("file://") || startsWith("file:///")) return this

    val pathPart = removePrefix("file://")
    return when {
        WINDOWS_DRIVE_WITH_COLON.matches(pathPart) -> "file:///$pathPart"
        WINDOWS_DRIVE_NO_COLON.matches(pathPart) -> {
            val drive = pathPart.first()
            val rest = pathPart.drop(1)
            "file:///$drive:$rest"
        }
        else -> this
    }
}
