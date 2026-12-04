package org.kotlinlsp.analysis.services

import com.intellij.openapi.project.Project
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModificationTrackerByEventFactoryBase

class ModificationTrackerFactory(project: Project) : KotlinModificationTrackerByEventFactoryBase(project)
