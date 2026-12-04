package org.kotlinlsp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.kotlinlsp.common.uriToPath

class UriToPath {
    private val path = "/Users/me/Library/Application Support/Code/kotlin-index/decompiled/android/os/Bundle.java"

    @Test
    fun `unencoded, as the client sends it`() = assertEquals(path, "file://$path".uriToPath())

    @Test
    fun `percent-encoded`() = assertEquals(path, "file://${path.replace(" ", "%20")}".uriToPath())

    @Test
    fun `a plain path stays`() = assertEquals(path, path.uriToPath())
}
