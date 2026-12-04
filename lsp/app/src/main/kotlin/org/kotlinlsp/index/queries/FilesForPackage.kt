package org.kotlinlsp.index.queries

import org.jetbrains.kotlin.name.FqName
import org.kotlinlsp.index.Index

fun Index.filesForPackage(fqName: FqName): List<String> = query { db -> db.filesOfPackage(fqName.asString()) }

fun Index.sourcesForPackage(fqName: FqName): List<String> = query { db ->
    db.sourcesOfPackage(fqName.asString())
}
