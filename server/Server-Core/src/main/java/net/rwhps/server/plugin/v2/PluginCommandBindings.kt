package net.rwhps.server.plugin.v2

import net.rwhps.server.plugin.api.Registration
import net.rwhps.server.plugin.api.command.CommandExecutor
import net.rwhps.server.util.game.command.CommandHandler

/**
 * One console or player command set per plugin. Serialize registration, detachment
 * and migration, but never run plugin callbacks under this monitor. A queued call
 * carries its own binding, so moving a definition does not reactivate stale work.
 */
internal class PluginCommandBindings<T>(
    private val scope: PluginResourceScope,
    private val dispatch: (Binding, Array<String>, T) -> Unit
) {
    class Binding(val executor: CommandExecutor) {
        @Volatile var active = true
        lateinit var command: CommandHandler.Command
    }

    private class Definition(
        val name: String, val parameters: String, val description: String, val executor: CommandExecutor
    ) {
        var binding: Binding? = null
    }

    private val definitions = ArrayList<Definition>()
    private var handler: CommandHandler? = null

    @Synchronized
    fun register(name: String, parameters: String, description: String, executor: CommandExecutor): Registration {
        check(scope.isActive()) { "Plugin command scope closed" }
        require(name.isNotBlank()) { "Command name cannot be blank" }
        require(definitions.none { it.name.equals(name, ignoreCase = true) }) {
            "Plugin command '$name' is already registered"
        }
        val definition = Definition(name, parameters, description, executor)
        val current = handler
        if (current == null) {
            // Reject malformed metadata immediately, even if the host attaches later.
            CommandHandler.Command(name, parameters, description, CommandHandler.CommandRunner<T> { _, _ -> })
        } else {
            current.runRegistrationTransaction {
                definition.binding = install(current, definition)
            }
        }
        definitions.add(definition)
        return scope.registration { remove(definition) }
    }

    @Synchronized
    fun attach(target: CommandHandler) {
        check(scope.isActive()) { "Plugin command scope closed" }
        val previous = handler
        if (previous === target) return
        val replacements = ArrayList<Binding>(definitions.size)
        // A failure leaves every old binding intact and publishes no partial set.
        target.runRegistrationTransaction {
            for (definition in definitions) replacements.add(install(target, definition))
        }
        handler = target
        definitions.forEachIndexed { i, definition ->
            detach(previous, definition)
            definition.binding = replacements[i]
        }
    }

    private fun install(target: CommandHandler, definition: Definition): Binding {
        check(!target.containsCommand(definition.name)) {
            "Plugin command '${definition.name}' conflicts with an existing command"
        }
        val binding = Binding(definition.executor)
        binding.command = target.register(
            definition.name, definition.parameters, definition.description,
            CommandHandler.CommandRunner<T> { args, sender ->
                if (binding.active) dispatch(binding, args, sender)
            }
        )
        return binding
    }

    @Synchronized
    private fun remove(definition: Definition) {
        definitions.remove(definition)
        detach(handler, definition)
    }

    private fun detach(previous: CommandHandler?, definition: Definition) {
        val binding = definition.binding ?: return
        binding.active = false
        previous?.removeCommand(definition.name, binding.command)
        definition.binding = null
    }
}
