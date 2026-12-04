package org.kotlinlsp.index.db

import com.intellij.openapi.project.Project
import kotlinx.serialization.Serializable
import org.jetbrains.kotlin.psi.KtFile
import org.kotlinlsp.common.read
import org.kotlinlsp.index.db.adapters.get
import org.kotlinlsp.index.db.adapters.put
import java.time.Instant

data class File(
    val path: String,
    val packageFqName: String,
    val lastModified: Instant,
    val modificationStamp: Long,
    val indexed: Boolean,
    val declarationKeys: MutableList<String> = mutableListOf()
) {
    companion object {
        fun fromKtFile(ktFile: KtFile, project: Project, indexed: Boolean): File = project.read {
            val packageFqName = ktFile.packageFqName.asString()
            File(
                packageFqName = packageFqName,
                path = ktFile.virtualFile.url,
                lastModified = Instant.ofEpochMilli(ktFile.virtualFile.timeStamp),
                modificationStamp = ktFile.modificationStamp,
                indexed = indexed,
            )
        }

        fun shouldBeSkipped(existingFile: File?, newFile: File) = existingFile != null &&
            !existingFile.lastModified.isBefore(newFile.lastModified) &&
            existingFile.modificationStamp >= newFile.modificationStamp &&
            (newFile.modificationStamp != 0L || existingFile.modificationStamp == 0L)
    }
}

fun File.toDto(): FileDto = FileDto(
    packageFqName = packageFqName,
    lastModified = lastModified.toEpochMilli(),
    modificationStamp = modificationStamp,
    indexed = indexed,
    declarationKeys = declarationKeys
)

@Serializable
data class FileDto(
    val packageFqName: String,
    val lastModified: Long,
    val modificationStamp: Long,
    val indexed: Boolean,
    val declarationKeys: List<String>
)

fun Database.file(path: String): File? {
    return filesDb.get<FileDto>(path)?.let {
        File(
            path = path,
            packageFqName = it.packageFqName,
            lastModified = Instant.ofEpochMilli(it.lastModified),
            modificationStamp = it.modificationStamp,
            indexed = it.indexed,
            declarationKeys = it.declarationKeys.toMutableList()
        )
    }
}

fun Database.setFile(file: File) {
    val dto = file.toDto()
    val previousPackageFqName = if (file.path.startsWith("file://")) {
        filesDb.get<FileDto>(file.path)?.packageFqName
    } else null

    filesDb.put(file.path, dto)

    if (file.path.startsWith("file://")) {
        updatePackageFiles(file.path, previousPackageFqName, file.packageFqName)
    }
}
