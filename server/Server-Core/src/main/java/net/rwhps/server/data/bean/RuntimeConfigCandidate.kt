package net.rwhps.server.data.bean

import com.google.gson.JsonParser
import net.rwhps.server.util.file.FileUtils
import net.rwhps.server.util.inline.toGson

/** Read-only preparation. Invalid reloads must never replace files with startup defaults. */
internal object RuntimeConfigCandidate {
    fun main(raw: String): BeanServerConfigFile {
        require(raw.isNotBlank()) { "ServerConfig.json is empty; existing runtime configuration was kept" }
        require(JsonParser.parseString(raw).isJsonObject) { "ServerConfig.json must be an object" }
        return BeanServerConfigFile::class.java.toGson(raw).normalized()
    }

    fun <T: AbstractBeanConfig> read(file: FileUtils, type: Class<T>, default: () -> T, required: Boolean = false): T {
        val value = if (!file.exists()) {
            require(!required) { "${file.name} is missing; runtime configuration was kept" }
            default()
        } else {
            val raw = file.file.readText(Charsets.UTF_8)
            require(raw.isNotBlank()) { "${file.name} is empty; runtime configuration was kept" }
            require(JsonParser.parseString(raw).isJsonObject) { "${file.name} must be an object" }
            net.rwhps.server.util.inline.toGson(raw, type)
        }
        value.bindFile(file)
        value.readProperty()
        return value
    }
}
