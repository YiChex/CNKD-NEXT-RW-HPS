package net.rwhps.server.dependent.redirections.game

import net.rwhps.server.dependent.redirections.game.CooperativeSurvivalVerdictTransformer as Hooks
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode

class CooperativeSurvivalVerdictTransformerTest {
    private val loader = object : ClassLoader() {}

    private fun fixture(owner: String, name: String, desc: String, body: MethodVisitor.() -> Unit): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        writer.visit(V11, ACC_PUBLIC, owner, null, "java/lang/Object", null)
        writer.visitMethod(ACC_PUBLIC, name, desc, null, null).apply {
            visitCode()
            body()
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun mission(defeatMethod: String) = fixture(Hooks.MISSION, "c", "(F)V") {
        val engine = "com/corrodinggames/rts/gameFramework/l"
        val ui = "com/corrodinggames/rts/gameFramework/f/g"
        val unit = "com/corrodinggames/rts/game/units/am"
        val end = Label()
        visitInsn(ACONST_NULL)
        visitVarInsn(ASTORE, 2)
        visitInsn(ICONST_1)
        visitVarInsn(ISTORE, 3)
        visitVarInsn(ALOAD, 0)
        visitFieldInsn(GETFIELD, Hooks.MISSION, "k", "Z")
        visitJumpInsn(IFEQ, end)
        visitVarInsn(ALOAD, 0)
        visitFieldInsn(GETFIELD, Hooks.MISSION, "m", "Z")
        visitJumpInsn(IFNE, end)
        visitInsn(ACONST_NULL)
        visitTypeInsn(INSTANCEOF, "com/corrodinggames/rts/game/units/d/e")
        visitInsn(POP)
        visitInsn(ACONST_NULL)
        visitFieldInsn(GETFIELD, unit, "bP", "Z")
        visitInsn(POP)
        visitVarInsn(ALOAD, 2)
        visitFieldInsn(GETFIELD, engine, "bs", "Lcom/corrodinggames/rts/game/n;")
        visitInsn(POP)
        visitVarInsn(ILOAD, 3)
        visitJumpInsn(IFEQ, end)
        visitVarInsn(ALOAD, 0)
        visitInsn(ICONST_1)
        visitFieldInsn(PUTFIELD, Hooks.MISSION, "m", "Z")
        visitVarInsn(ALOAD, 2)
        visitFieldInsn(GETFIELD, engine, "bS", "L$ui;")
        visitMethodInsn(INVOKEVIRTUAL, ui, defeatMethod, "()V", false)
        visitLabel(end)
        visitInsn(RETURN)
    }

    @Test fun `matched mission gains one verdict bridge and the baked copy stays unchanged`() {
        val result = Hooks.transform(loader, Hooks.MISSION, null, null, mission("H"))!!
        assertEquals("transformed", Hooks.status(loader).verdict)
        val node = ClassNode().also { ClassReader(result).accept(it, 0) }
        assertEquals(1, node.fields.count { it.name == Hooks.PATCH_MARKER })
        val calls = node.methods.single().instructions.filterIsInstance<MethodInsnNode>()
        assertEquals(1, calls.count { it.owner == Hooks.BRIDGE && it.name == "shouldDefeat" })
        assertNull(Hooks.transform(loader, Hooks.MISSION, null, null, result))
        assertEquals("marker_present", Hooks.status(loader).verdict)
    }

    @Test fun `unknown mission layout keeps native code without changing other loaders`() {
        assertNull(Hooks.transform(loader, Hooks.MISSION, null, null, mission("other")))
        assertEquals("native_fallback", Hooks.status(loader).verdict)
        assertEquals("not_observed", Hooks.status(object : ClassLoader() {}).verdict)
    }

    @Test fun `load diagnostics need both the guard marker and the resync listener`() {
        fun observe(desc: String, tag: Boolean, call: Boolean): String {
            val bytes = fixture(Hooks.LOADER, "a", desc) {
                if (tag) {
                    visitLdcInsn("L${Hooks.LOADER};a${Hooks.LOAD_DESC}LE:onTrue")
                    visitInsn(POP)
                }
                if (call) {
                    repeat(4) { visitInsn(ACONST_NULL) }
                    visitMethodInsn(INVOKEVIRTUAL, Hooks.BRIDGE, "invoke",
                        "(Ljava/lang/Object;Ljava/lang/String;[Ljava/lang/Object;)V", false)
                }
                visitInsn(ICONST_1)
                visitInsn(IRETURN)
            }
            assertNull(Hooks.transform(loader, Hooks.LOADER, null, null, bytes))
            return Hooks.status(loader).resync
        }
        assertEquals("missing_method", observe("()Z", true, true))
        assertEquals("guard_missing", observe(Hooks.LOAD_DESC, true, false))
        assertEquals("guard_missing", observe(Hooks.LOAD_DESC, false, true))
        assertEquals("guard_observed", observe(Hooks.LOAD_DESC, true, true))
        assertEquals("not_observed", Hooks.status(null).resync)
    }
}
