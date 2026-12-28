package net.rwhps.asm.transformer

import net.rwhps.asm.api.listener.RedirectionListener
import net.rwhps.asm.data.MethodTypeInfoValue
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.tree.ClassNode
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider

class TrueReturnListenerTest {
    object Events : RedirectionListener {
        val calls = mutableListOf<List<Any?>>()
        override fun invoke(obj: Any, desc: String, vararg args: Any?) {
            calls.add(listOf(obj, desc) + args)
        }
    }

    @TempDir lateinit var directory: Path

    private val descriptor = "(Ljava/lang/Object;ZZZ)Z"
    private fun spec() = MethodTypeInfoValue("Sample", "load", descriptor, false, Events::class.java)

    private fun compile(debug: Boolean, parameterOnly: Boolean = false): ByteArray {
        val source = directory.resolve("Sample.java")
        Files.writeString(source, """
            public final class Sample {
                ${if (parameterOnly) "public Sample(int seed) {}" else ""}
                public boolean load(Object input, boolean a, boolean b, boolean c) {
                    if (input == null) throw new IllegalArgumentException();
                    if (!a) return false;
                    if (b && c) return true;
                    input = null;
                    a = false;
                    try {
                        if (c) throw new IllegalStateException();
                        return b;
                    } catch (IllegalStateException handled) {
                        return true;
                    }
                }
                public static boolean other(long stamp, double d) { return stamp > d; }
                public static boolean empty() { return true; }
            }
        """.trimIndent())
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "--release", "11", if (debug) "-g" else "-g:none", source.toString()))
        return Files.readAllBytes(directory.resolve("Sample.class"))
    }

    private fun patch(bytes: ByteArray, vararg hooks: MethodTypeInfoValue): ByteArray {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        ListenerImpl.ListenerPartialMethodsTransformer().transform(node, arrayListOf(*hooks))
        return ClassWriter(ClassWriter.COMPUTE_FRAMES).also { node.accept(it) }.toByteArray()
    }

    private fun load(bytes: ByteArray): Class<*> = object : ClassLoader(Events::class.java.classLoader) {
        fun define() = defineClass("Sample", bytes, 0, bytes.size)
    }.define()

    private fun verify(bytes: ByteArray) {
        val type = load(bytes)
        val instance = type.getConstructor().newInstance()
        val method = type.declaredMethods.single { it.name == "load" }
        val stream = Any()
        for (a in listOf(true, false)) for (b in listOf(true, false)) for (c in listOf(true, false)) {
            Events.calls.clear()
            val success = a && (b || c)
            assertEquals(success, method.invoke(instance, stream, a, b, c))
            if (success) {
                assertEquals(listOf(instance, spec().desc + "LE", stream, a, b, c), Events.calls.single())
            } else assertTrue(Events.calls.isEmpty())
        }
        Events.calls.clear()
        val thrown = assertThrows(InvocationTargetException::class.java) {
            method.invoke(instance, null, true, true, true)
        }
        assertTrue(thrown.cause is IllegalArgumentException)
        assertTrue(Events.calls.isEmpty())
    }

    @Test fun `only successful exits notify with original flags with or without debug labels`() {
        for (debug in listOf(true, false)) verify(patch(compile(debug), spec().onTrueReturn()))
    }

    @Test fun `old unconditional baked call is upgraded once and preserves handlers`() {
        val old = patch(compile(false), spec())
        val once = patch(old, spec().onTrueReturn())
        verify(once)
        val twice = patch(once, spec().onTrueReturn())
        assertArrayEquals(once, twice)
        verify(twice)
    }

    @Test fun `entry listeners remain distinct and still see a rejected load`() {
        val before = MethodTypeInfoValue("Sample", "load", descriptor, true, Events::class.java)
        val type = load(patch(compile(true), before, spec().onTrueReturn()))
        val method = type.declaredMethods.single { it.name == "load" }
        val instance = type.getConstructor().newInstance()
        Events.calls.clear()
        method.invoke(instance, Any(), false, true, true)
        assertEquals(spec().desc + "LS", Events.calls.single()[1])
        Events.calls.clear()
        method.invoke(instance, Any(), true, true, true)
        assertEquals(listOf(spec().desc + "LS", spec().desc + "LE"), Events.calls.map { it[1] })
        assertThrows(IllegalArgumentException::class.java) { before.onTrueReturn() }
        assertThrows(IllegalArgumentException::class.java) {
            MethodTypeInfoValue("Sample", "load", "()V", false, Events::class.java).onTrueReturn()
        }
    }

    @Test fun `listener works on a class that requires constructor arguments`() {
        val type = load(patch(compile(true, parameterOnly = true), spec().onTrueReturn()))
        val instance = type.getConstructor(Int::class.javaPrimitiveType).newInstance(1)
        assertEquals(1, type.declaredConstructors.size)
        Events.calls.clear()
        val method = type.declaredMethods.single { it.name == "load" }
        assertEquals(true, method.invoke(instance, Any(), true, true, true))
        assertSame(instance, Events.calls.single()[0])
    }

    @Test fun `static methods support wide arguments and no arguments`() {
        val hooks = arrayOf("other" to "(JD)Z", "empty" to "()Z").map { (name, desc) ->
            MethodTypeInfoValue("Sample", name, desc, false, Events::class.java).onTrueReturn()
        }.toTypedArray()
        val once = patch(compile(false), *hooks)
        val twice = patch(once, *hooks)
        assertArrayEquals(once, twice)
        val type = load(twice)
        Events.calls.clear()
        val other = type.declaredMethods.single { it.name == "other" }
        assertEquals(false, other.invoke(null, 1L, 2.0))
        assertEquals(true, other.invoke(null, 2L, 1.0))
        assertEquals(listOf(type, hooks[0].desc + "LE", 2L, 1.0), Events.calls.single())
        assertEquals(true, type.getMethod("empty").invoke(null))
        assertEquals(2, Events.calls.size)
    }
}
