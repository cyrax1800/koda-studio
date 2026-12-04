package org.kotlinlsp.index.worker

import com.intellij.openapi.project.Project
import com.intellij.psi.util.parentOfType
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.psiUtil.isAbstract
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.isProtected
import org.jetbrains.kotlin.psi.psiUtil.isTopLevelKtOrJavaMember
import org.kotlinlsp.common.read
import org.kotlinlsp.index.db.Database
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.db.File
import org.kotlinlsp.index.db.file
import org.kotlinlsp.index.db.id
import org.kotlinlsp.index.db.putDeclarations
import org.kotlinlsp.index.db.setFile

fun indexKtFile(project: Project, ktFile: KtFile, db: Database) {
    val newFile = File.fromKtFile(ktFile, project, indexed = true)

    val existingFile = db.file(newFile.path)
    if (
        File.shouldBeSkipped(existingFile = existingFile, newFile = newFile) &&
        existingFile?.indexed == true
    ) return

    existingFile?.declarationKeys?.let {
        db.declarationsDb.remove(it)
    }

    val declarations = project.read {
        val list = mutableListOf<Declaration>()
        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitDeclaration(dcl: KtDeclaration) {
                val record = declarationRecord(newFile.path, dcl)
                if (record != null) list.add(record)
                super.visitDeclaration(dcl)
            }
        })
        list
    }

    db.putDeclarations(declarations)

    newFile.declarationKeys.addAll(declarations.map { it.id() })
    db.setFile(newFile)
}

private fun KtCallableDeclaration.writtenType(): String = typeReference?.text
    ?: if (this is KtNamedFunction && hasBlockBody()) "Unit" else ""

private fun declarationRecord(path: String, dcl: KtDeclaration): Declaration? {
    val name = dcl.name ?: return null
    val startOffset = dcl.textOffset
    val endOffset = dcl.textOffset + name.length

    return when (dcl) {
        is KtNamedFunction -> {
            if (dcl.isLocal) return null
            val parentFqName = if (dcl.parent is KtClassBody) {
                (dcl.parent.parent as? KtClassOrObject)?.fqName?.asString() ?: ""
            } else ""

            Declaration.Function(
                name,
                dcl.fqName?.asString() ?: "",
                dcl.isExtensionDeclaration(),
                dcl.isTopLevel,
                dcl.isPrivate() || dcl.isProtected(),
                path,
                startOffset,
                endOffset,
                dcl.valueParameters.map {
                    Declaration.Function.Parameter(
                        it.nameAsSafeName.asString(),
                        it.writtenType(),
                        it.hasDefaultValue() || it.isVarArg,
                    )
                },
                dcl.writtenType(),
                parentFqName,
                dcl.receiverTypeReference?.getShortTypeText() ?: ""
            )
        }

        is KtObjectDeclaration -> {
            if (dcl.isObjectLiteral() || dcl.isCompanion()) return null
            Declaration.Class(
                name = name,
                isTopLevel = dcl.isTopLevel(),
                isPrivate = dcl.isPrivate() || dcl.isProtected(),
                type = Declaration.Class.Type.OBJECT,
                fqName = dcl.fqName?.asString() ?: "",
                file = path,
                startOffset = startOffset,
                endOffset = endOffset
            )
        }

        is KtTypeAlias -> {
            Declaration.Class(
                name = name,
                isTopLevel = dcl.isTopLevel(),
                isPrivate = dcl.isPrivate() || dcl.isProtected(),
                type = Declaration.Class.Type.TYPE_ALIAS,
                fqName = dcl.fqName?.asString() ?: "",
                file = path,
                startOffset = startOffset,
                endOffset = endOffset
            )
        }

        is KtClass -> {
            if (dcl is KtEnumEntry) {
                return Declaration.EnumEntry(
                    name,
                    dcl.fqName?.asString() ?: "",
                    path,
                    startOffset,
                    endOffset,
                    dcl.parentOfType<KtClass>()?.fqName?.asString() ?: ""
                )
            }

            val type = when {
                dcl.isEnum() -> Declaration.Class.Type.ENUM_CLASS
                dcl.isAnnotation() -> Declaration.Class.Type.ANNOTATION_CLASS
                dcl.isInterface() -> Declaration.Class.Type.INTERFACE
                dcl.isAbstract() -> Declaration.Class.Type.ABSTRACT_CLASS
                else -> Declaration.Class.Type.CLASS
            }

            Declaration.Class(
                name,
                dcl.isTopLevelKtOrJavaMember(),
                dcl.isPrivate() || dcl.isProtected(),
                type,
                dcl.fqName?.asString() ?: "",
                path,
                startOffset,
                endOffset
            )
        }

        is KtParameter -> {
            if (!dcl.hasValOrVar()) return null
            val constructor = dcl.parentOfType<KtPrimaryConstructor>() ?: return null
            val clazz = constructor.parentOfType<KtClassOrObject>() ?: return null

            Declaration.Field(
                name,
                dcl.fqName?.asString() ?: "",
                dcl.isExtensionDeclaration(),
                dcl.isTopLevelKtOrJavaMember(),
                path,
                startOffset,
                endOffset,
                dcl.writtenType(),
                clazz.fqName?.asString() ?: "",
                isPrivate = dcl.isPrivate() || dcl.isProtected(),
            )
        }

        is KtProperty -> {
            if (dcl.isLocal) return null
            val owner = dcl.parentOfType<KtClassOrObject>()
            if (owner == null) {
                return Declaration.Field(
                    name,
                    dcl.fqName?.asString() ?: "",
                    dcl.isExtensionDeclaration(),
                    dcl.isTopLevelKtOrJavaMember(),
                    path,
                    startOffset,
                    endOffset,
                    dcl.writtenType(),
                    "",
                    receiverFqName = dcl.receiverTypeReference?.getShortTypeText() ?: "",
                    isPrivate = dcl.isPrivate(),
                )
            }

            Declaration.Field(
                name,
                dcl.fqName?.asString() ?: "",
                dcl.isExtensionDeclaration(),
                dcl.isTopLevelKtOrJavaMember(),
                path,
                startOffset,
                endOffset,
                dcl.writtenType(),
                owner.fqName?.asString() ?: "",
                receiverFqName = dcl.receiverTypeReference?.getShortTypeText() ?: "",
                isPrivate = dcl.isPrivate() || dcl.isProtected(),
            )
        }

        else -> null
    }
}
