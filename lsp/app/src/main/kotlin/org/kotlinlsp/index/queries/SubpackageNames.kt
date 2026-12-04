package org.kotlinlsp.index.queries

import org.kotlinlsp.index.Index

fun Index.subpackageNames(fqName: String): Set<String> = query { db -> db.subpackageNames(fqName) }
