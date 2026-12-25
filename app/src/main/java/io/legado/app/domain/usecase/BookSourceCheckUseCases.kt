package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.CheckSourceSettings

class StartBookSourceCheckUseCase(private val gateway: BookSourceCheckGateway) {
    suspend operator fun invoke(
        sourceIds: Set<String>,
        keyword: String,
        settings: CheckSourceSettings? = null,
    ) = gateway.check(sourceIds, keyword, settings)
}
