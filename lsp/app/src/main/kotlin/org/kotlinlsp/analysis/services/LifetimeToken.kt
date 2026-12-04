@file:OptIn(KaPlatformInterface::class)
package org.kotlinlsp.analysis.services

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ModificationTracker
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.lifetime.KaLifetimeToken
import org.jetbrains.kotlin.analysis.api.platform.lifetime.KotlinLifetimeTokenFactory
import org.jetbrains.kotlin.analysis.api.platform.lifetime.ModificationTrackerWithInvalidationReason
import kotlin.reflect.KClass

class LspLifetimeToken(private val validityTracker: ModificationTracker) : KaLifetimeToken() {
    private val createdAt = validityTracker.modificationCount

    override fun isValid(): Boolean = validityTracker.modificationCount == createdAt

    override fun getInvalidationReason(): String =
        (validityTracker as? ModificationTrackerWithInvalidationReason)?.getInvalidationReason()
            ?: "The analysis session was invalidated"

    override fun isAccessible(): Boolean = true

    override fun getInaccessibilityReason(): String = error("The token is always accessible")
}

class LspLifetimeTokenFactory : KotlinLifetimeTokenFactory {
    override val identifier: KClass<out KaLifetimeToken> = LspLifetimeToken::class

    override fun create(project: Project, modificationTracker: ModificationTracker): KaLifetimeToken =
        LspLifetimeToken(modificationTracker)
}
