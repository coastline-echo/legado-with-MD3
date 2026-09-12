package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource

/** 导入流程专用的书源推荐保留分；不属于本地去重关系分析。 */
fun bookSourceImportValueScore(source: BookSource): Int = listOf(
    source.ruleSearch,
    source.ruleExplore,
    source.ruleBookInfo,
    source.ruleToc,
    source.ruleContent,
).count { it != null } * 10 + if (!source.loginUrl.isNullOrBlank()) 2 else 0
