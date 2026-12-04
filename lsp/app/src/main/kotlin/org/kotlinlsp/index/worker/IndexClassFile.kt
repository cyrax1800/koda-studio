package org.kotlinlsp.index.worker

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.impl.cache.ModifierFlags
import com.intellij.psi.impl.java.stubs.JavaStubElementTypes
import com.intellij.psi.impl.java.stubs.PsiClassStub
import com.intellij.psi.impl.java.stubs.PsiModifierListStub
import com.intellij.psi.stubs.StubElement
import com.intellij.psi.util.parentOfType
import org.jetbrains.kotlin.analysis.decompiler.stub.file.ClsKotlinBinaryClassCache
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.psiUtil.isAbstract
import org.jetbrains.kotlin.psi.psiUtil.isExtensionDeclaration
import org.jetbrains.kotlin.psi.psiUtil.isTopLevelKtOrJavaMember
import org.jetbrains.kotlin.psi.stubs.impl.KotlinClassStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.KotlinFunctionStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.KotlinObjectStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.KotlinParameterStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.KotlinPropertyStubImpl
import org.jetbrains.kotlin.psi.stubs.impl.KotlinTypeAliasStubImpl
import org.kotlinlsp.analysis.services.JavaStubBuilder
import org.kotlinlsp.analysis.services.KotlinStubBuilder
import org.kotlinlsp.common.read
import org.kotlinlsp.index.db.Database
import org.kotlinlsp.index.db.Declaration
import org.kotlinlsp.index.db.File
import org.kotlinlsp.index.db.file
import org.kotlinlsp.index.db.id
import org.kotlinlsp.index.db.putDeclarations
import org.kotlinlsp.index.db.setFile
import java.time.Instant

fun indexClassFile(project: Project, virtualFile: VirtualFile, db: Database) {
    if (virtualFile.isDirectory || virtualFile.extension != "class") return

    val existingFile = db.file(virtualFile.url)
    val newFile = File(
        path = virtualFile.url,
        packageFqName = existingFile?.packageFqName ?: "",
        lastModified = Instant.ofEpochMilli(virtualFile.timeStamp),
        modificationStamp = 0L,
        indexed = true,
        declarationKeys = mutableListOf()
    )

    if (
        File.shouldBeSkipped(existingFile = existingFile, newFile = newFile) &&
        existingFile?.indexed == true
    ) return

    val internalPath = virtualFile.url
        .substringAfter("!/")
        .removePrefix("file://")
        .removeSuffix(".class")
        .trimStart('/')

    if (internalPath.contains("$")) return

    val fqName = internalPath.replace('/', '.').replace('\\', '.')
    if (fqName.isBlank()) return

    val simpleName = fqName.substringAfterLast('.')
    val declarations = mutableListOf<Declaration>()

    val kotlinStubBuilder = KotlinStubBuilder.instance(project)
    val javaStubBuilder = JavaStubBuilder.instance(project)
    val binaryClassCache = ClsKotlinBinaryClassCache.getInstance()
    val bytes = runCatching { virtualFile.contentsToByteArray() }.getOrNull() ?: return

    val stub = kotlinStubBuilder.createStub(virtualFile, bytes, binaryClassCache)
        ?: javaStubBuilder.createStub(virtualFile, bytes, binaryClassCache)

    if (stub != null) {
        project.read {
            collectStubDeclarations(stub, virtualFile.url, declarations)
        }
    } else {
        declarations.add(
            Declaration.Class(
                name = simpleName,
                isTopLevel = true,
                isPrivate = false,
                type = Declaration.Class.Type.CLASS,
                fqName = fqName,
                file = virtualFile.url,
                startOffset = -1,
                endOffset = -1
            )
        )
    }

    db.putDeclarations(declarations)

    val fileRecord = File(
        path = virtualFile.url,
        packageFqName = fqName.substringBeforeLast('.', ""),
        lastModified = Instant.ofEpochMilli(virtualFile.timeStamp),
        modificationStamp = 0L,
        indexed = true,
        declarationKeys = declarations.map { it.id() }.toMutableList()
    )
    db.setFile(fileRecord)
}

private fun collectStubDeclarations(
    parentStub: StubElement<*>,
    fileUrl: String,
    declarations: MutableList<Declaration>
) {
    for (childStub in parentStub.childrenStubs) {
        when (childStub) {
            is PsiClassStub<*> -> {
                val modifiers = childStub.findChildStubByElementType(JavaStubElementTypes.MODIFIER_LIST) as? PsiModifierListStub
                val mask = modifiers?.modifiersMask ?: 0
                if (mask and ModifierFlags.PUBLIC_MASK == 0) continue
                val name = childStub.name ?: continue
                val qName = childStub.qualifiedName ?: continue
                val type = when {
                    childStub.isAnnotationType -> Declaration.Class.Type.ANNOTATION_CLASS
                    childStub.isEnum -> Declaration.Class.Type.ENUM_CLASS
                    childStub.isInterface -> Declaration.Class.Type.INTERFACE
                    mask and ModifierFlags.ABSTRACT_MASK != 0 -> Declaration.Class.Type.ABSTRACT_CLASS
                    else -> Declaration.Class.Type.CLASS
                }
                declarations.add(
                    Declaration.Class(
                        name = name,
                        isTopLevel = parentStub !is PsiClassStub<*>,
                        isPrivate = false,
                        type = type,
                        fqName = qName,
                        file = fileUrl,
                        startOffset = 0,
                        endOffset = name.length,
                    )
                )
                collectStubDeclarations(childStub, fileUrl, declarations)
            }
            is KotlinFunctionStubImpl -> {
                val psi = childStub.psi
                val parentFqName = (psi.parentOfType<KtClassOrObject>())?.fqName?.asString() ?: ""
                declarations.add(
                    Declaration.Function(
                        childStub.name ?: "",
                        childStub.fqName?.asString() ?: "",
                        childStub.isExtension,
                        childStub.isTopLevel,
                        psi.isHidden(),
                        fileUrl,
                        0,
                        childStub.name?.length ?: 0,
                        psi.valueParameters.map {
                            Declaration.Function.Parameter(
                                it.nameAsSafeName.asString(),
                                it.typeReference?.getShortTypeText() ?: "",
                                it.hasDefaultValue() || it.isVarArg,
                            )
                        },
                        psi.typeReference?.getShortTypeText() ?: "",
                        parentFqName,
                        psi.receiverTypeReference?.getShortTypeText() ?: ""
                    )
                )
            }
            is KotlinObjectStubImpl -> {
                if (childStub.isObjectLiteral) continue
                val psi = childStub.psi
                if (psi.isCompanion()) {
                    collectStubDeclarations(childStub, fileUrl, declarations)
                    continue
                }
                val name = childStub.name ?: continue
                declarations.add(
                    Declaration.Class(
                        name = name,
                        isTopLevel = childStub.isTopLevel,
                        isPrivate = psi.isHidden(),
                        type = Declaration.Class.Type.OBJECT,
                        fqName = childStub.fqName?.asString() ?: "",
                        file = fileUrl,
                        startOffset = 0,
                        endOffset = name.length,
                    )
                )
                collectStubDeclarations(childStub, fileUrl, declarations)
            }
            is KotlinTypeAliasStubImpl -> {
                val name = childStub.name ?: continue
                val psi = childStub.psi
                declarations.add(
                    Declaration.Class(
                        name = name,
                        isTopLevel = childStub.isTopLevel,
                        isPrivate = psi.isHidden(),
                        type = Declaration.Class.Type.TYPE_ALIAS,
                        fqName = childStub.fqName?.asString() ?: "",
                        file = fileUrl,
                        startOffset = 0,
                        endOffset = name.length,
                    )
                )
            }
            is KotlinClassStubImpl -> {
                val psi = childStub.psi
                if (psi is KtEnumEntry) {
                    declarations.add(
                        Declaration.EnumEntry(
                            childStub.name ?: "",
                            childStub.fqName?.asString() ?: "",
                            fileUrl,
                            0,
                            childStub.name?.length ?: 0,
                            childStub.parentStub.psi.parentOfType<KtClass>()?.fqName?.asString() ?: ""
                        )
                    )
                    continue
                }

                val type = when {
                    psi.isEnum() -> Declaration.Class.Type.ENUM_CLASS
                    psi.isAnnotation() -> Declaration.Class.Type.ANNOTATION_CLASS
                    psi.isInterface() -> Declaration.Class.Type.INTERFACE
                    psi.isAbstract() -> Declaration.Class.Type.ABSTRACT_CLASS
                    else -> Declaration.Class.Type.CLASS
                }

                declarations.add(
                    Declaration.Class(
                        psi.name ?: "",
                        psi.isTopLevelKtOrJavaMember(),
                        psi.isHidden(),
                        type,
                        childStub.fqName?.asString() ?: "",
                        fileUrl,
                        0,
                        childStub.name?.length ?: 0,
                    )
                )
                collectStubDeclarations(childStub, fileUrl, declarations)
            }
            is KotlinPropertyStubImpl -> {
                val psi = childStub.psi
                if (psi.isLocal) continue
                val owner = psi.parentOfType<KtClassOrObject>()
                declarations.add(
                    Declaration.Field(
                        psi.name ?: "",
                        childStub.fqName?.asString() ?: "",
                        psi.isExtensionDeclaration(),
                        psi.isTopLevelKtOrJavaMember(),
                        fileUrl,
                        0,
                        childStub.name?.length ?: 0,
                        psi.typeReference?.getShortTypeText() ?: "",
                        owner?.fqName?.asString() ?: "",
                        receiverFqName = psi.receiverTypeReference?.getShortTypeText() ?: "",
                        isPrivate = psi.isHidden(),
                    )
                )
            }
            is KotlinParameterStubImpl -> {
                val psi = childStub.psi
                if (!psi.hasValOrVar()) continue
                val constructor = psi.parentOfType<KtPrimaryConstructor>() ?: continue
                val clazz = constructor.parentOfType<KtClassOrObject>() ?: continue
                declarations.add(
                    Declaration.Field(
                        childStub.name ?: "",
                        childStub.fqName?.asString() ?: "",
                        psi.isExtensionDeclaration(),
                        psi.isTopLevelKtOrJavaMember(),
                        fileUrl,
                        0,
                        childStub.name?.length ?: 0,
                        psi.typeReference?.getShortTypeText() ?: "",
                        clazz.fqName?.asString() ?: "",
                        isPrivate = psi.isHidden(),
                    )
                )
            }
            else -> {
                if (childStub.childrenStubs.isNotEmpty()) {
                    collectStubDeclarations(childStub, fileUrl, declarations)
                }
            }
        }
    }
}

private fun KtModifierListOwner.isHidden(): Boolean =
    hasModifier(KtTokens.PRIVATE_KEYWORD) || hasModifier(KtTokens.PROTECTED_KEYWORD) || hasModifier(KtTokens.INTERNAL_KEYWORD)
