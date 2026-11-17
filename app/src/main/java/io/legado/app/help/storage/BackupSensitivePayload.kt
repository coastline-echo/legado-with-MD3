package io.legado.app.help.storage

/** 书源中需要单独加密保存的字段；普通书源载荷不再携带这些字段。 */
data class BookSourceSensitivePayload(
    val bookSourceUrl: String,
    val header: String? = null,
    val loginUrl: String? = null,
    val loginUi: String? = null,
    val loginCheckJs: String? = null,
)

/** HTTP TTS 中需要单独加密保存的字段。 */
data class HttpTtsSensitivePayload(
    val id: Long,
    val header: String? = null,
    val loginUrl: String? = null,
    val loginUi: String? = null,
    val loginCheckJs: String? = null,
)

/** 服务器敏感配置侧载荷。 */
data class ServerSensitivePayload(
    val id: Long,
    val config: String? = null,
)

/** RSS 源中需要单独加密保存的字段。 */
data class RssSourceSensitivePayload(
    val sourceUrl: String,
    val header: String? = null,
    val loginUrl: String? = null,
    val loginUi: String? = null,
    val loginCheckJs: String? = null,
)
