/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.util.console.tab

import net.rwhps.server.game.manage.HeadlessModuleManage
import org.jline.reader.Candidate

/**
 *
 *
 * @date 2024/2/7 9:12
 * @author Dr (dr@der.kim)
 */
class PlayerPositionCompletion(
    private val onlyAi: Boolean,
    private val onlyPlayer: Boolean
) : AbstractTabCompletion {
    internal fun accepts(isAi: Boolean): Boolean = (!onlyAi || isAi) && (!onlyPlayer || !isAi)

    override fun complete(paramsIn: String, candidates: MutableList<Candidate>) {
        if (!HeadlessModuleManage.initHPS()) return
        val prefix = paramsIn.replace("\"", "")
        HeadlessModuleManage.hps.room.playerManage.playerAll.eachAllFind({
            accepts(it.isAi) && it.name.startsWith(prefix)
        }) {
            val target = if (it.isAi) "${it.name}@${it.position}" else it.name
            val quote = if (paramsIn.startsWith("\"")) "" else "\""
            candidates += Candidate("$quote$target$quote")
        }
    }
}
