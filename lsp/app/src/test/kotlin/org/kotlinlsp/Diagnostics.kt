package org.kotlinlsp

import org.eclipse.lsp4j.PublishDiagnosticsParams

fun MutableList<PublishDiagnosticsParams>.reportAfter(suffix: String, action: () -> Unit): PublishDiagnosticsParams {
    val before = count { it.uri.endsWith(suffix) }
    action()
    val deadline = System.currentTimeMillis() + 120_000
    while (count { it.uri.endsWith(suffix) } <= before) {
        check(System.currentTimeMillis() < deadline) { "no diagnostics for $suffix" }
        Thread.sleep(50)
    }
    return last { it.uri.endsWith(suffix) }
}
