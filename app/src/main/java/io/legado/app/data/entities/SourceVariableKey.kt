package io.legado.app.data.entities

/** 长度按 Kotlin String 计，避免源地址与变量名中的下划线造成跨源前缀冲突。 */
fun sourceVariablePrefix(sourceUrl: String): String = "v2_${sourceUrl.length}_${sourceUrl}_"

fun sourceVariableKey(sourceUrl: String, key: String): String = sourceVariablePrefix(sourceUrl) + key

/** 旧键没有转义。仅迁移唯一归属明确的键，其余保留原值，绝不猜测所有者。 */
internal fun migratedVariableKey(key: String, owners: Set<String>): String? {
    if (!key.startsWith("v_")) return null
    var owner: String? = null
    var delimiter = key.indexOf('_', 3)
    while (delimiter >= 0) {
        val candidate = key.substring(2, delimiter)
        if (candidate in owners) {
            if (owner != null) return null
            owner = candidate
        }
        delimiter = key.indexOf('_', delimiter + 1)
    }
    return owner?.let { sourceVariableKey(it, key.substring(it.length + 3)) }
}
