package io.legado.app.help.config

import android.content.Context.MODE_PRIVATE
import androidx.core.content.edit
import splitties.init.appCtx

object SourceConfig {
    private val sp = appCtx.getSharedPreferences("SourceConfig", MODE_PRIVATE)
    fun setBookScore(origin: String, name: String, author: String, score: Int) {
        sp.edit {
            val preScore = getBookScore(origin, name, author)
            var newScore = score
            if (preScore != 0) {
                newScore = score - preScore
            }

            putInt(origin, getSourceScore(origin) + newScore)

            putInt("${origin}_${name}_${author}", score)
        }
    }

    fun getBookScore(origin: String, name: String, author: String): Int {
        return sp.getInt("${origin}_${name}_${author}", 0)
    }

    fun getSourceScore(origin: String): Int {
        return sp.getInt(origin, 0)
    }


    fun removeSource(origin: String, survivingSourceUrls: Set<String> = emptySet()) {
        if (origin.isBlank()) return
        sp.all.keys.filter {
            it == origin || (it.startsWith("${origin}_") &&
                survivingSourceUrls.none { other -> it == other || it.startsWith("${other}_") })
        }.let {
            sp.edit {
                it.forEach {
                    remove(it)
                }
            }
        }
    }


}
