package org.kotlinlsp.index.worker

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import org.kotlinlsp.index.db.Database
import org.kotlinlsp.index.db.adapters.get
import org.kotlinlsp.index.db.adapters.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

private val PACKAGE_REGEX = Regex("""^\s*package\s+([A-Za-z0-9_$.`]+)\s*;?""")

fun indexSourceFile(project: Project, virtualFile: VirtualFile, db: Database) {
    if (virtualFile.isDirectory) return
    if (db.sourceFilesDb.get<String>(virtualFile.url) != null) return

    val ext = virtualFile.extension?.lowercase()
    if (ext != "kt" && ext != "java") return

    val packageFqName = extractPackageHeader(virtualFile)
    db.addSourceFile(packageFqName, virtualFile.url)
    db.sourceFilesDb.put(virtualFile.url, "1")
}

internal fun extractPackageHeader(virtualFile: VirtualFile): String {
    return runCatching {
        BufferedReader(InputStreamReader(virtualFile.inputStream, StandardCharsets.UTF_8), 4096).use { reader ->
            var inBlockComment = false
            var linesRead = 0
            while (linesRead < 256) {
                val rawLine = reader.readLine() ?: break
                linesRead++
                var line = rawLine
                if (inBlockComment) {
                    val endIdx = line.indexOf("*/")
                    if (endIdx < 0) continue
                    inBlockComment = false
                    line = line.substring(endIdx + 2)
                }
                while (true) {
                    val trimmed = line.trimStart()
                    if (trimmed.isEmpty() || trimmed.startsWith("//")) break
                    if (trimmed.startsWith("/*")) {
                        val endIdx = trimmed.indexOf("*/", 2)
                        if (endIdx < 0) {
                            inBlockComment = true
                            break
                        }
                        line = trimmed.substring(endIdx + 2)
                        continue
                    }
                    if (trimmed.startsWith("@file:") || trimmed.startsWith("@")) break
                    val match = PACKAGE_REGEX.find(trimmed)
                    if (match != null) {
                        return match.groupValues[1].replace("`", "")
                    }
                    if (trimmed.startsWith("import ") ||
                        trimmed.startsWith("public ") ||
                        trimmed.startsWith("class ") ||
                        trimmed.startsWith("interface ") ||
                        trimmed.startsWith("object ") ||
                        trimmed.startsWith("enum ") ||
                        trimmed.startsWith("fun ") ||
                        trimmed.startsWith("val ") ||
                        trimmed.startsWith("var ") ||
                        trimmed.startsWith("sealed ") ||
                        trimmed.startsWith("data ") ||
                        trimmed.startsWith("internal ") ||
                        trimmed.startsWith("private ") ||
                        trimmed.startsWith("abstract ")
                    ) {
                        return ""
                    }
                    break
                }
            }
            ""
        }
    }.getOrDefault("")
}
