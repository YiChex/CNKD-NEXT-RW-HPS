/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *  
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.util.console

import net.rwhps.server.data.global.Data
import net.rwhps.server.util.console.tab.TabDefaultEnum
import org.jline.reader.Candidate
import org.jline.reader.Completer
import org.jline.reader.LineReader
import org.jline.reader.ParsedLine

/**
 *
 *
 * @date 2023/12/10 17:26
 * @author Dr (dr@der.kim)
 */
class TabCompleter : Completer {
    override fun complete(reader: LineReader, line: ParsedLine, candidates: MutableList<Candidate>) {
        val words = line.words()
        val index = line.wordIndex()
        val typed = line.word().take(line.wordCursor())
        val commands = Data.SERVER_COMMAND.commandList
        if (index == 0) {
            commands.eachAll {
                if (it.text.startsWith(typed, ignoreCase = true) && it.text != typed) {
                    candidates += Candidate(it.text)
                }
            }
            return
        }

        val name = words.firstOrNull() ?: return
        val command = commands.find { it.text.equals(name, ignoreCase = true) } ?: return
        val param = command.params.getOrNull(index - 1) ?: return
        TabDefaultEnum.from(param.name)?.tabCompletion?.complete(typed, candidates)
    }
}
