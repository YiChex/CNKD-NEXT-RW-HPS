package net.rwhps.asm.transformer

import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type
import org.objectweb.asm.tree.*

/** A successful boolean return is the only point at which a load has committed. */
internal object TrueReturnListener {
    fun install(method: MethodNode, marker: String, template: InsnList) {
        val code = method.instructions
        val installed = "$marker:onTrue"
        if (code.any { it is LdcInsnNode && it.cst == installed }) return
        val returns = code.toArray().filter { it.opcode == IRETURN }
        if (returns.isEmpty()) return

        // Runtime instrumentation can see a baked, unconditional end listener. Replace
        // only the exact sequence emitted for this owner, descriptor and listener.
        val expected = template.toArray()
        val existing = code.toArray().filterIsInstance<LdcInsnNode>().filter { it.cst == marker }
        if (existing.isNotEmpty()) {
            val offset = expected.indexOfFirst { it is LdcInsnNode && it.cst == marker }
            val oldCalls = existing.map { constant ->
                var first: AbstractInsnNode = constant
                repeat(offset) { first = first.previous ?: return }
                val actual = generateSequence(first) { it.next }.take(expected.size).toList()
                // Rewritten calls use saved local slots. Never stack another hook over
                // an already upgraded or unrecognised registration.
                if (actual.size != expected.size || expected.indices.any { !matches(expected[it], actual[it]) }) return
                actual
            }
            oldCalls.forEach { call -> call.forEach(code::remove) }
        }

        // A native loader may reuse parameter slots. Save the original receiver and
        // arguments before any branch, without boxing or creating an array on failure.
        val entry = InsnList()
        entry.add(LdcInsnNode(installed))
        entry.add(InsnNode(POP))
        val types = buildList {
            if (method.access and ACC_STATIC == 0) add(Type.getType(Any::class.java))
            addAll(Type.getArgumentTypes(method.desc))
        }
        val base = maxOf(method.maxLocals, types.sumOf { it.size })
        var slot = 0
        for (type in types) {
            entry.add(VarInsnNode(type.getOpcode(ILOAD), slot))
            entry.add(VarInsnNode(type.getOpcode(ISTORE), base + slot))
            slot += type.size
        }
        method.maxLocals = base + slot
        code.insert(entry)

        for (exit in returns) {
            val skip = LabelNode()
            val hook = InsnList()
            hook.add(InsnNode(DUP))
            hook.add(JumpInsnNode(IFEQ, skip))
            for (instruction in expected) {
                val copy = instruction.clone(emptyMap())
                if (copy is VarInsnNode) copy.`var` += base
                hook.add(copy)
            }
            hook.add(skip)
            code.insertBefore(exit, hook)
        }
    }

    private fun matches(a: AbstractInsnNode, b: AbstractInsnNode): Boolean =
        a.opcode == b.opcode && when (a) {
            is VarInsnNode -> b is VarInsnNode && a.`var` == b.`var`
            is LdcInsnNode -> b is LdcInsnNode && a.cst == b.cst
            is FieldInsnNode -> b is FieldInsnNode && a.owner == b.owner && a.name == b.name && a.desc == b.desc
            is MethodInsnNode -> b is MethodInsnNode && a.owner == b.owner && a.name == b.name && a.desc == b.desc && a.itf == b.itf
            is TypeInsnNode -> b is TypeInsnNode && a.desc == b.desc
            is InsnNode -> b is InsnNode
            else -> false
        }
}
